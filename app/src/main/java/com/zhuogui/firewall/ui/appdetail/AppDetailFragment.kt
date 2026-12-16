package com.zhuogui.firewall.ui.appdetail

import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.zhuogui.firewall.data.entity.ConnectionLog
import com.zhuogui.firewall.data.entity.FirewallRule
import com.zhuogui.firewall.databinding.FragmentAppDetailBinding
import com.zhuogui.firewall.ui.MainViewModel
import com.zhuogui.firewall.ui.adapter.ConnectionListItem
import com.zhuogui.firewall.ui.adapter.GroupedConnectionAdapter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.net.InetAddress

/**
 * APP 详情页：展示单个 APP 的所有网络连接
 *
 * 支持：
 * - 按主域名后缀（如 douyincdn.com）和 IP 网段自动分组展示
 * - 实时关键词搜索过滤（同时过滤分组与分组内条目，搜索时自动展开命中分组）
 * - 一键禁用/放行整组或单条域名/IP
 * - 域名 / IP / 全部显示模式，按时间 / 域名 / IP 排序，去重
 */
class AppDetailFragment : Fragment() {

    companion object {
        const val ARG_PACKAGE_NAME = "packageName"
        const val ARG_APP_NAME = "appName"

        private val MULTI_PART_TLDS = setOf(
            "com.cn", "net.cn", "org.cn", "gov.cn", "edu.cn", "ac.cn",
            "co.uk", "org.uk", "co.jp", "ne.jp", "or.jp",
            "com.hk", "com.tw", "com.au", "com.sg", "com.br"
        )

        fun newInstance(packageName: String, appName: String): AppDetailFragment {
            return AppDetailFragment().apply {
                arguments = Bundle().apply {
                    putString(ARG_PACKAGE_NAME, packageName)
                    putString(ARG_APP_NAME, appName)
                }
            }
        }
    }

    private var _binding: FragmentAppDetailBinding? = null
    private val binding get() = _binding!!
    private val viewModel: MainViewModel by viewModels(ownerProducer = { requireActivity() })
    private lateinit var adapter: GroupedConnectionAdapter

    private var packageName: String = ""
    private var appName: String = ""

    private var currentMode: String = "domain"
    private val _displayMode = MutableStateFlow("domain")
    private val _deduplicate = MutableStateFlow(true)
    private val _groupEnabled = MutableStateFlow(true)
    private val _sortMode = MutableStateFlow("time")
    private val _activeTab = MutableStateFlow(0) // 0 = 已允许, 1 = 已阻止
    private val _searchQuery = MutableStateFlow("")
    private val _expandedGroups = MutableStateFlow<Set<String>>(emptySet())

    // 当前视图下各分组对应的连接条目缓存，供“禁用整组/放行整组”使用
    private var currentGroupLogs: Map<String, List<ConnectionLog>> = emptyMap()
    private var currentVisibleLogs: List<ConnectionLog> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        packageName = arguments?.getString(ARG_PACKAGE_NAME) ?: ""
        appName = arguments?.getString(ARG_APP_NAME) ?: ""
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentAppDetailBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        // 紧凑顶部栏直接展示应用名和包名
        binding.toolbar.title = appName
        binding.toolbar.subtitle = packageName
        binding.toolbar.setNavigationOnClickListener {
            requireActivity().supportFragmentManager.popBackStack()
        }

        // 初始化分组 Adapter
        adapter = GroupedConnectionAdapter(
            onGroupClick = { header ->
                val current = _expandedGroups.value.toMutableSet()
                if (header.groupKey in current) {
                    current.remove(header.groupKey)
                } else {
                    current.add(header.groupKey)
                }
                _expandedGroups.value = current
            },
            onGroupBlockToggle = { header ->
                toggleGroupBlock(header)
            },
            onBlock = { log ->
                blockConnection(log)
            },
            onUnblock = { log ->
                unblockConnection(log)
            },
            onItemClick = { log ->
                showConnectionDetails(log)
            }
        )

        binding.recyclerView.layoutManager = LinearLayoutManager(requireContext())
        binding.recyclerView.adapter = adapter

        // 搜索框监听
        binding.etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val q = s?.toString()?.trim().orEmpty()
                _searchQuery.value = q
                binding.btnClearSearch.visibility = if (q.isNotEmpty()) View.VISIBLE else View.GONE
            }
            override fun afterTextChanged(s: Editable?) {}
        })
        binding.btnClearSearch.setOnClickListener {
            binding.etSearch.setText("")
        }

        // 分组与去重开关
        binding.chipGroupByDomain.isChecked = true
        binding.chipGroupByDomain.setOnCheckedChangeListener { _, isChecked ->
            _groupEnabled.value = isChecked
        }
        binding.chipDeduplicate.isChecked = true
        binding.chipDeduplicate.setOnCheckedChangeListener { _, isChecked ->
            _deduplicate.value = isChecked
        }

        setupModeChips()
        setupSortChips()

        // 一键全部阻止（仅阻止当前筛选出的列表）
        binding.btnBlockAll.setOnClickListener {
            val list = currentVisibleLogs
            if (list.isNotEmpty()) {
                MaterialAlertDialogBuilder(requireContext())
                    .setTitle("提示")
                    .setMessage("确定要阻止当前列表中显示的 ${list.size} 条连接地址吗？")
                    .setPositiveButton("确定") { _, _ ->
                        list.forEach { log -> blockConnection(log) }
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
        }

        // 一键全部放行
        binding.btnAllowAll.setOnClickListener {
            MaterialAlertDialogBuilder(requireContext())
                .setTitle("提示")
                .setMessage("确定要放行该应用已阻止的所有连接地址吗？")
                .setPositiveButton("确定") { _, _ ->
                    viewLifecycleOwner.lifecycleScope.launch {
                        val rules = viewModel.allRules.value.filter { it.packageName == packageName }
                        rules.forEach { rule -> viewModel.deleteRule(rule) }
                    }
                }
                .setNegativeButton("取消", null)
                .show()
        }

        // 选项卡切换
        binding.tabLayout.addOnTabSelectedListener(object : com.google.android.material.tabs.TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: com.google.android.material.tabs.TabLayout.Tab) {
                _activeTab.value = tab.position
            }
            override fun onTabUnselected(tab: com.google.android.material.tabs.TabLayout.Tab) {}
            override fun onTabReselected(tab: com.google.android.material.tabs.TabLayout.Tab) {}
        })

        // 合并数据流并构建列表
        viewLifecycleOwner.lifecycleScope.launch {
            val filterStateFlow = combine(
                _displayMode,
                _deduplicate,
                _groupEnabled,
                _sortMode,
                _activeTab
            ) { mode, dedup, group, sort, tab ->
                FilterConfig(mode, dedup, group, sort, tab)
            }

            combine(
                viewModel.getConnectionsForPackage(packageName),
                viewModel.allRules,
                filterStateFlow,
                _searchQuery,
                _expandedGroups
            ) { logs, rules, cfg, query, expandedSet ->
                buildUiState(logs, rules, cfg, query, expandedSet)
            }.collectLatest { state ->
                currentGroupLogs = state.groupLogs
                currentVisibleLogs = state.visibleLogs

                binding.tabLayout.getTabAt(0)?.text = "已允许 (${state.allowedCount})"
                binding.tabLayout.getTabAt(1)?.text = "已阻止 (${state.blockedCount})"

                adapter.setDisplayMode(state.mode)
                adapter.submitList(state.items)
                updateEmptyState(state.items, _searchQuery.value.isNotEmpty())
            }
        }
    }

    private data class FilterConfig(
        val mode: String,
        val dedup: Boolean,
        val group: Boolean,
        val sort: String,
        val activeTab: Int
    )

    private data class UiState(
        val items: List<ConnectionListItem>,
        val groupLogs: Map<String, List<ConnectionLog>>,
        val visibleLogs: List<ConnectionLog>,
        val allowedCount: Int,
        val blockedCount: Int,
        val mode: String
    )

    private fun buildUiState(
        logs: List<ConnectionLog>,
        rules: List<FirewallRule>,
        cfg: FilterConfig,
        query: String,
        expandedSet: Set<String>
    ): UiState {
        // 1. 按最新规则计算每条记录的拦截状态
        val mappedLogs = logs.map { log ->
            val ruleBlocked = isLogBlockedByRules(log, rules)
            if (ruleBlocked) {
                log.copy(blocked = true, status = "BLOCKED")
            } else {
                log.copy(blocked = false, status = if (log.status == "BLOCKED") "SUCCESS" else log.status)
            }
        }.toMutableList()

        // 2. 补充暂无历史日志的黑名单规则作为虚拟条目（展示在已阻止页）
        val appRules = rules.filter { (it.packageName == packageName || it.packageName == "*") && it.blocked }
        appRules.forEach { rule ->
            val exists = mappedLogs.any { log ->
                isRuleTargetMatch(rule.target, log.destIp, log.destDomain)
            }
            if (!exists) {
                mappedLogs.add(
                    ConnectionLog(
                        id = -rule.id,
                        packageName = packageName,
                        appName = appName,
                        destIp = if (rule.type == "ip") rule.target else "0.0.0.0",
                        destPort = 0,
                        destDomain = if (rule.type == "domain") rule.target else null,
                        protocol = "ALL",
                        blocked = true,
                        status = "BLOCKED",
                        timestamp = rule.createdAt
                    )
                )
            }
        }

        // 3. 搜索过滤（同时匹配域名、IP、主域名分组名、端口）
        val q = query.trim().lowercase()
        val searchFiltered = if (q.isEmpty()) {
            mappedLogs
        } else {
            mappedLogs.filter { log ->
                val domain = log.destDomain?.lowercase().orEmpty()
                val ip = log.destIp.lowercase()
                val (groupKey, _) = extractGroupKey(log, cfg.mode)
                domain.contains(q) || ip.contains(q) || groupKey.contains(q) || log.destPort.toString().contains(q)
            }
        }

        // 4. 统计已允许/已阻止数量（按当前去重设置统计更直观）
        val dedupKey: (ConnectionLog) -> String = { log ->
            when (cfg.mode) {
                "ip" -> log.destIp
                else -> log.destDomain ?: log.destIp
            }
        }
        val allAllowed = searchFiltered.filter { !it.blocked && it.status != "BLOCKED" }
        val allBlocked = searchFiltered.filter { it.blocked || it.status == "BLOCKED" }
        val allowedCount = if (cfg.dedup) allAllowed.distinctBy(dedupKey).size else allAllowed.size
        val blockedCount = if (cfg.dedup) allBlocked.distinctBy(dedupKey).size else allBlocked.size

        // 5. 按当前选项卡过滤 + 去重 + 排序
        val tabLogs = if (cfg.activeTab == 1) allBlocked else allAllowed
        val deduped = if (cfg.dedup) tabLogs.distinctBy(dedupKey) else tabLogs
        val sorted = applySort(deduped, cfg.sort)

        if (!cfg.group) {
            val flatItems = sorted.map { ConnectionListItem.ConnectionEntry(it, isIndented = false) }
            return UiState(flatItems, emptyMap(), sorted, allowedCount, blockedCount, cfg.mode)
        }

        // 6. 按主域名后缀 / IP 自动分组
        val groupedMap = LinkedHashMap<String, MutableList<ConnectionLog>>()
        val groupIsIp = HashMap<String, Boolean>()
        for (log in sorted) {
            val (gKey, isIp) = extractGroupKey(log, cfg.mode)
            groupedMap.getOrPut(gKey) { mutableListOf() }.add(log)
            groupIsIp[gKey] = isIp
        }

        // 分组排序：按分组内条目数或最新时间/名称排序（域名组优先于纯 IP 组，组内已排好序）
        val sortedGroups = groupedMap.entries.sortedWith(
            compareBy<Map.Entry<String, MutableList<ConnectionLog>>> { groupIsIp[it.key] == true }
                .thenByDescending {
                    when (cfg.sort) {
                        "time" -> it.value.maxOfOrNull { l -> l.timestamp } ?: 0L
                        else -> 0L
                    }
                }
                .thenBy { it.key }
        )

        val items = mutableListOf<ConnectionListItem>()
        val forceExpand = q.isNotEmpty() // 搜索时自动展开所有命中的分组
        for ((gKey, gLogs) in sortedGroups) {
            val isIp = groupIsIp[gKey] == true
            val isExpanded = forceExpand || (gKey in expandedSet)
            val allBlockedInGroup = gLogs.all { it.blocked || it.status == "BLOCKED" }
            val displayName = if (isIp) "IP 分组 · $gKey" else gKey
            items.add(
                ConnectionListItem.GroupHeader(
                    groupKey = gKey,
                    displayName = displayName,
                    isIpGroup = isIp,
                    count = gLogs.size,
                    isExpanded = isExpanded,
                    allBlocked = allBlockedInGroup
                )
            )
            if (isExpanded) {
                for (log in gLogs) {
                    items.add(ConnectionListItem.ConnectionEntry(log, isIndented = true))
                }
            }
        }

        return UiState(items, groupedMap, sorted, allowedCount, blockedCount, cfg.mode)
    }

    /**
     * 提取分组 Key：
     * - 域名：提取主域名后缀（如 v3-web.douyincdn.com -> douyincdn.com，a.b.sina.com.cn -> sina.com.cn）
     * - IP：按 /24 网段分组（如 110.242.68.12 -> 110.242.68.*）
     */
    private fun extractGroupKey(log: ConnectionLog, mode: String): Pair<String, Boolean> {
        val domain = if (mode == "ip") null else log.destDomain?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (domain != null) {
            val parts = domain.split(".")
            if (parts.size >= 2) {
                val lastTwo = "${parts[parts.size - 2]}.${parts[parts.size - 1]}"
                val rootDomain = if (parts.size >= 3 && lastTwo in MULTI_PART_TLDS) {
                    "${parts[parts.size - 3]}.$lastTwo"
                } else {
                    lastTwo
                }
                return rootDomain to false
            }
            return domain to false
        }

        val ip = log.destIp.trim()
        val ipParts = ip.split(".")
        val ipGroup = if (ipParts.size == 4) {
            "${ipParts[0]}.${ipParts[1]}.${ipParts[2]}.*"
        } else {
            "其他 IP"
        }
        return ipGroup to true
    }

    /**
     * 一键禁用/放行整组
     */
    private fun toggleGroupBlock(header: ConnectionListItem.GroupHeader) {
        val logsInGroup = currentGroupLogs[header.groupKey].orEmpty()
        if (!header.isIpGroup) {
            // 域名分组：直接针对主域名（如 douyincdn.com）添加/删除规则，自动覆盖所有子域名
            val rootDomain = header.groupKey.trim().lowercase()
            if (header.allBlocked) {
                val matching = viewModel.allRules.value.filter { rule ->
                    (rule.packageName == packageName || rule.packageName == "*") &&
                            rule.blocked &&
                            (rule.target.equals(rootDomain, ignoreCase = true) ||
                                    rule.target.lowercase().endsWith(".$rootDomain"))
                }
                matching.forEach { viewModel.deleteRule(it) }
                // 也清理组内其他可能存在的单条 IP 规则
                logsInGroup.forEach { unblockConnection(it) }
            } else {
                val exists = viewModel.allRules.value.any { rule ->
                    rule.packageName == packageName &&
                            rule.target.equals(rootDomain, ignoreCase = true) &&
                            rule.blocked
                }
                if (!exists) {
                    viewModel.allRules.value
                        .filter { it.packageName == packageName && it.target.equals(rootDomain, ignoreCase = true) && !it.blocked }
                        .forEach { viewModel.deleteRule(it) }
                    viewModel.addRule(
                        FirewallRule(
                            packageName = packageName,
                            target = rootDomain,
                            blocked = true,
                            type = "domain"
                        )
                    )
                }
            }
        } else {
            // IP 分组：批量禁用/放行组内所有 IP
            if (header.allBlocked) {
                logsInGroup.forEach { unblockConnection(it) }
            } else {
                logsInGroup.forEach { blockConnection(it) }
            }
        }
    }

    private fun showConnectionDetails(log: ConnectionLog) {
        val target = when (currentMode) {
            "ip" -> log.destIp
            else -> log.destDomain ?: log.destIp
        }

        viewLifecycleOwner.lifecycleScope.launch {
            val allLogs = viewModel.getConnectionsForPackage(packageName).first()
            val matchedLogs = allLogs.filter {
                if (currentMode == "ip") {
                    it.destIp == target
                } else {
                    (it.destDomain ?: it.destIp) == target
                }
            }

            val sb = StringBuilder()
            val df = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault())

            matchedLogs.forEachIndexed { index, item ->
                sb.append("${index + 1}. [${df.format(java.util.Date(item.timestamp))}] ")
                sb.append("${item.protocol} | ")
                sb.append("端口: ${item.destPort} | ")

                val isItemBlocked = isLogBlockedByRules(item, viewModel.allRules.value)
                if (isItemBlocked || item.status == "BLOCKED") {
                    sb.append("状态: 已拦截\n")
                } else {
                    sb.append("状态: ${item.status}\n")
                }
                sb.append("   IP: ${item.destIp}:${item.destPort}")
                if (item.destDomain != null) {
                    sb.append(" (域名: ${item.destDomain})")
                }
                sb.append("\n\n")
            }

            if (sb.isEmpty()) {
                sb.append("暂无详细连接记录")
            }

            MaterialAlertDialogBuilder(requireContext())
                .setTitle("连接详情 (${if (currentMode == "ip") "IP" else "域名"}): $target")
                .setMessage(sb.toString().trim())
                .setPositiveButton("确定", null)
                .show()
        }
    }

    private fun setupModeChips() {
        binding.chipDomain.setOnClickListener { switchMode("domain") }
        binding.chipIp.setOnClickListener { switchMode("ip") }
        binding.chipAll.setOnClickListener { switchMode("all") }
        switchMode("domain")
    }

    private fun switchMode(mode: String) {
        currentMode = mode
        _displayMode.value = mode
        binding.chipDomain.isChecked = mode == "domain"
        binding.chipIp.isChecked = mode == "ip"
        binding.chipAll.isChecked = mode == "all"
    }

    private fun setupSortChips() {
        binding.chipSortTime.setOnClickListener { switchSort("time") }
        binding.chipSortDomain.setOnClickListener { switchSort("domain") }
        binding.chipSortIp.setOnClickListener { switchSort("ip") }
        switchSort("time")
    }

    private fun switchSort(sort: String) {
        _sortMode.value = sort
        binding.chipSortTime.isChecked = sort == "time"
        binding.chipSortDomain.isChecked = sort == "domain"
        binding.chipSortIp.isChecked = sort == "ip"
    }

    private fun applySort(logs: List<ConnectionLog>, sort: String): List<ConnectionLog> {
        return when (sort) {
            "domain" -> logs.sortedWith(
                compareBy<ConnectionLog> { it.destDomain ?: it.destIp }
                    .thenByDescending { it.timestamp }
            )
            "ip" -> logs.sortedWith(
                compareBy<ConnectionLog> { ipToSortKey(it.destIp) }
                    .thenByDescending { it.timestamp }
            )
            "time" -> logs.sortedByDescending { it.timestamp }
            else -> logs
        }
    }

    private fun ipToSortKey(ip: String): Long {
        return try {
            val addr = InetAddress.getByName(ip)
            val bytes = addr.address
            if (bytes.size == 4) {
                ((bytes[0].toLong() and 0xFF) shl 24) or
                        ((bytes[1].toLong() and 0xFF) shl 16) or
                        ((bytes[2].toLong() and 0xFF) shl 8) or
                        (bytes[3].toLong() and 0xFF)
            } else 0L
        } catch (e: Exception) {
            0L
        }
    }

    private fun isRuleTargetMatch(ruleTarget: String, destIp: String, destDomain: String?): Boolean {
        val target = ruleTarget.trim().lowercase()
        if (target.isEmpty()) return false
        if (target == destIp.lowercase()) return true
        val domain = destDomain?.trim()?.lowercase() ?: return false
        if (target == domain) return true
        return domain.endsWith(".$target")
    }

    private fun isLogBlockedByRules(log: ConnectionLog, rules: List<FirewallRule>): Boolean {
        val applicable = rules.filter { it.packageName == log.packageName || it.packageName == "*" }
        val allowedByWhitelist = applicable.any { !it.blocked && isRuleTargetMatch(it.target, log.destIp, log.destDomain) }
        if (allowedByWhitelist) return false
        return applicable.any { it.blocked && isRuleTargetMatch(it.target, log.destIp, log.destDomain) }
    }

    private fun blockConnection(log: ConnectionLog) {
        val target = when (currentMode) {
            "ip" -> log.destIp
            else -> log.destDomain ?: log.destIp
        }.trim().lowercase()
        val exists = viewModel.allRules.value.any { rule ->
            rule.packageName == packageName && rule.target.equals(target, ignoreCase = true) && rule.blocked
        }
        if (exists) return

        viewModel.allRules.value
            .filter { it.packageName == packageName && it.target.equals(target, ignoreCase = true) && !it.blocked }
            .forEach { viewModel.deleteRule(it) }

        val type = if (currentMode == "ip" || log.destDomain == null) "ip" else "domain"
        val rule = FirewallRule(
            packageName = packageName,
            target = target,
            blocked = true,
            type = type
        )
        viewModel.addRule(rule)
    }

    private fun unblockConnection(log: ConnectionLog) {
        val target = when (currentMode) {
            "ip" -> log.destIp
            else -> log.destDomain ?: log.destIp
        }.trim().lowercase()

        val matchingBlockRules = viewModel.allRules.value.filter { rule ->
            (rule.packageName == packageName || rule.packageName == "*") &&
                    rule.blocked &&
                    isRuleTargetMatch(rule.target, log.destIp, log.destDomain)
        }
        if (matchingBlockRules.isNotEmpty()) {
            matchingBlockRules.forEach { viewModel.deleteRule(it) }
        } else {
            viewModel.deleteRuleByTarget(packageName, target)
        }
    }

    private fun updateEmptyState(items: List<ConnectionListItem>, isSearching: Boolean) {
        binding.tvEmpty.text = if (isSearching) "未找到匹配的域名或 IP" else "暂无连接数据\n启动 VPN 后开始监控"
        binding.tvEmpty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        binding.recyclerView.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
