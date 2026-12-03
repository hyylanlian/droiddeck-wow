package com.droiddeck.launcher.wow

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.droiddeck.launcher.core.GameEnvironment
import com.droiddeck.launcher.frontend.AddedGames
import com.droiddeck.launcher.runtime.WowAddons
import com.droiddeck.launcher.session.ComponentsManager
import com.droiddeck.launcher.session.GameEnvironmentStore
import com.droiddeck.launcher.session.ProtonDefault
import com.droiddeck.launcher.session.SessionState
import com.droiddeck.launcher.stores.InstalledStoreGame
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreGameSidecar
import com.droiddeck.launcher.stores.StoreInstallRoot
import com.droiddeck.launcher.stores.StoresState
import com.droiddeck.launcher.stores.download.DownloadEntry
import com.droiddeck.launcher.stores.download.DownloadQueue
import com.droiddeck.launcher.stores.formatBytes
import com.droiddeck.launcher.ui.FrontEndActions
import com.droiddeck.launcher.ui.FrontEndState
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The 魔兽无限服 store page: install/update the ARM64 client, start it through DroidDeck's Play path (which runs
 * [WoWLaunch.prepare] first), and edit the per-game settings that decide what Proton and the client see.
 */
@Composable
internal fun WoWInfinitePage(s: FrontEndState, a: FrontEndActions, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val running = s.running != null || SessionState.running
    var refresh by remember { mutableStateOf(0) }
    val entry: DownloadEntry? = StoresState.download("${Store.WOWINFINITE.id}:${WoWInfiniteBackend.ID}")
    val busy = entry?.state?.let {
        it == com.droiddeck.launcher.stores.download.DownloadState.QUEUED ||
            it == com.droiddeck.launcher.stores.download.DownloadState.RUNNING ||
            it == com.droiddeck.launcher.stores.download.DownloadState.PAUSED
    } == true
    val folder = remember(refresh, StoresState.installed, entry?.state) { WoWInstall.installedFolder(ctx) }
    var check by remember { mutableStateOf<WoWClientDownloader.VersionCheckResult?>(null) }
    var checking by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var dialog by remember { mutableStateOf<PageDialog?>(null) }
    val auth by WoWAuth.ui.collectAsState()

    LaunchedEffect(folder?.path, refresh) {
        check = null
        if (folder == null) return@LaunchedEffect
        checking = true
        check = withContext(Dispatchers.IO) { WoWClientDownloader.check(folder, WoWPrefs.region(ctx).patchRegion) }
        checking = false
    }

    val updateRoot = { folder?.parentFile?.parentFile ?: StoreInstallRoot.installRoot(ctx) }
    val installedItem = WoWInfiniteBackend.catalogItem(ctx, folder != null)

    fun startInstall() {
        message = null
        val targets = StoreInstallRoot.targets(ctx)
        val preferred = StoreInstallRoot.defaultTarget(ctx)?.root
        if (folder == null && targets.size > 1 && preferred == null) dialog = PageDialog.Targets else {
            StoresState.install(ctx, installedItem, preferred ?: targets.firstOrNull()?.root)
        }
    }

    fun startUpdate() {
        message = null
        StoresState.install(ctx, installedItem, updateRoot())
    }

    fun play() {
        message = null
        val current = folder ?: return
        scope.launch {
            val game = withContext(Dispatchers.IO) {
                var found = WoWInstall.playableGame(ctx, current)
                if (found == null) {
                    // A folder adopted from outside the store roots is listed only after a scan.
                    AddedGames.scan(ctx)
                    found = WoWInstall.playableGame(ctx, current)
                }
                if (found != null) WoWLaunch.applyNoSteam(ctx, current)
                found
            }
            if (game == null) {
                message = "游戏目录未被 DroidDeck 识别（存储权限或路径不可见），请查看诊断"
            } else {
                a.onSteamGame(game)
            }
        }
    }

    fun uninstall() {
        val current = folder ?: return
        if (WoWPrefs.adoptedFolder(ctx) == current.path) {
            scope.launch {
                withContext(Dispatchers.IO) { WoWInstall.uninstall(ctx, current) }
                refresh++
            }
            return
        }
        val sidecar = StoreGameSidecar.find(ctx, Store.WOWINFINITE, WoWInfiniteBackend.ID) ?: return
        StoresState.uninstall(ctx, InstalledStoreGame(sidecar, current)) { refresh++ }
    }

    Column(
        modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Header(folder, check, checking, busy)
        entry?.let { download ->
            if (download.isActive) {
                LinearProgressIndicator(Modifier.fillMaxWidth().height(4.dp))
                Text(
                    download.detail.ifBlank { "正在处理…" } +
                        if (download.bytesDone > 0) "（${formatBytes(download.bytesDone)}）" else "",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { DownloadQueue.cancel(ctx, download.key) }) { Text("取消") }
                }
            }
            download.error?.let {
                Text("安装失败：$it", fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
            }
        }

        if (!busy) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                when {
                    folder == null -> Button(onClick = { startInstall() }) { Text("安装") }
                    check?.isOutdated == true -> Button(onClick = { startUpdate() }) {
                        Text("更新到 ${check?.remoteVersion.orEmpty()}")
                    }
                    else -> Button(onClick = { play() }, enabled = !running) { Text("开始游戏") }
                }
                if (folder == null) {
                    OutlinedButton(onClick = { dialog = PageDialog.Locate }) { Text("定位已有文件") }
                } else {
                    if (check?.isOutdated == true) OutlinedButton(onClick = { play() }, enabled = !running) { Text("仍然启动（旧版本）") }
                    OutlinedButton(onClick = { startUpdate() }, enabled = !running) { Text("检查更新") }
                    OutlinedButton(onClick = { dialog = PageDialog.Uninstall }) { Text("卸载") }
                }
            }
        }
        message?.let { Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.error) }
        notice?.let { Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        when (val state = auth) {
            is WoWAuth.Ui.Failed -> Text("浏览器登录：${state.text}", fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
            is WoWAuth.Ui.Waiting -> Text("浏览器登录：${state.text}", fontSize = 12.sp)
            else -> Unit
        }

        Section("安装位置")
        Text(
            folder?.path ?: StoreInstallRoot.installRoot(ctx).absolutePath + "（未安装）",
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        folder?.let {
            Text(
                "剩余空间 " + formatBytes(StoreInstallRoot.availableBytes(it)) + "，已安装版本 " +
                    (WoWClientDownloader.installedVersion(it) ?: "未知"),
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Section("区域")
        ChoiceRow(WoWRegion.entries.map { it.patchRegion to it.label }, WoWPrefs.region(ctx).patchRegion, enabled = !busy) { value ->
            WoWRegion.of(value)?.let {
                WoWPrefs.setRegion(ctx, it)
                refresh++
            }
        }
        if (WoWPrefs.region(ctx).china) {
            Text("国服由网易运营：浏览器登录使用网易账号，客户端文本/语音为中文。", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }

        Section("分辨率")
        ChoiceRow(
            WoWResolution.entries.map { it.size to (it.label + if (it.experimental) "（实验性）" else "") },
            WoWPrefs.resolution(ctx).size,
            enabled = !busy,
        ) { value ->
            WoWResolution.of(value)?.let {
                WoWPrefs.setResolution(ctx, it)
                scope.launch {
                    // configureGame may rescan the library; it must not run on the UI thread.
                    folder?.let { f -> withContext(Dispatchers.IO) { WoWLaunch.configureGame(ctx, f) } }
                    refresh++
                }
            }
        }
        Text("原生：" + WoWPrefs.nativeResolution(ctx), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text("720p 自适应：" + WoWResolution.FIT_720.actualSize(ctx), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)

        Section("性能")
        ChoiceRow(
            WoWPerfMode.entries.map { it.id to it.label },
            WoWPrefs.perfMode(ctx).id,
            enabled = !busy,
        ) { value ->
            WoWPrefs.setPerfMode(ctx, WoWPerfMode.of(value))
            scope.launch {
                folder?.let { f -> withContext(Dispatchers.IO) { WoWLaunch.configureGame(ctx, f) } }
                refresh++
            }
        }
        Text("散热优先会缓存 DXVK 动态资源并缩短帧队列；标准模式保持默认。", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)

        Section("帧率上限")
        ChoiceRow(
            listOf("0" to "关闭", "60" to "60", "90" to "90", "120" to "120"),
            WoWPrefs.frameCap(ctx).toString(),
            enabled = !busy,
        ) { value ->
            WoWPrefs.setFrameCap(ctx, value.toInt())
            scope.launch {
                folder?.let { f -> withContext(Dispatchers.IO) { WoWLaunch.configureGame(ctx, f) } }
                refresh++
            }
        }
        Text("通过 DXVK 的 dxgi.maxFrameRate 限制帧率；选“关闭”会删除该设置。", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)

        Section("运行模式")
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Switch(
                checked = WoWPrefs.bionic(ctx),
                onCheckedChange = { enabled ->
                    WoWPrefs.setBionic(ctx, enabled)
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            folder?.let { current ->
                                if (enabled) {
                                    WoWLaunch.ensureBionic(ctx, current, true)
                                } else {
                                    // Clearing the pick removes this game's Bionic entry; the Proton itself stays installed.
                                    AddedGames.single(ctx, current.path)?.let { game ->
                                        ProtonDefault.requestGame(ctx, java.lang.Long.toUnsignedString(game.appId), null)
                                    }
                                }
                            }
                        }
                        refresh++
                    }
                },
                enabled = !busy,
            )
            Text(if (WoWPrefs.bionic(ctx)) "Bionic（无 proot）" else "DroidDeck 默认", fontSize = 13.sp)
        }
        Text(
            "全局 DroidDeck 设置“Run without proot”会开启；本游戏优先使用已安装的 DroidDeck-Bionic Proton。",
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (ComponentsManager.protons(ctx).none { ComponentsManager.bionicTool(it.dir.name) }) {
            Text("未安装 DroidDeck-Bionic，请在「组件」页安装（Proton 列表）", fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
        }

        Section("浏览器登录")
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Switch(
                checked = WoWPrefs.browserLogin(ctx),
                onCheckedChange = { enabled ->
                    if (enabled) WoWPrefs.setBrowserLogin(ctx, true) else WoWAuth.signOut(ctx)
                    refresh++
                },
                enabled = !busy,
            )
            Text(if (WoWPrefs.browserLogin(ctx)) "已启用" else "未启用", fontSize = 13.sp)
            OutlinedButton(onClick = { WoWAuth.signOut(ctx); refresh++ }, enabled = !busy) { Text("退出登录") }
        }
        Text("不保存密码：登录在 Battle.net 网页完成，只把一次性会话交给 Wine 前缀。", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)

        Section("机器身份")
        val identity = WoWIdentity.load(ctx)
        Text(identity.computerName, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        OutlinedButton(onClick = { dialog = PageDialog.ResetIdentity }, enabled = !busy && !running) { Text("重置") }
        Text("换设备或恢复备份时会自动重新生成；重置后 Battle.net 会把本机当作新电脑。", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)

        Section("配置方案")
        OutlinedButton(onClick = { dialog = PageDialog.Profiles(folder) }, enabled = !busy) { Text("管理 WTF 方案") }

        Section("插件")
        val addonsDir = folder?.let { WoWPaths.addonsDir(it) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { addonsDir?.let { a.onBrowseFiles(it) } }, enabled = addonsDir != null) { Text("打开插件目录") }
            OutlinedButton(
                onClick = {
                    val current = folder ?: return@OutlinedButton
                    val game = WoWInstall.playableGame(ctx, current) ?: return@OutlinedButton
                    a.onAddonImport(game, WowAddons.Target(WoWPaths.FLAVOR, WoWPaths.addonsDir(current)))
                },
                enabled = folder != null,
            ) { Text("导入 ZIP") }
        }
        Text("插件的安装/更新/启用与商店游戏一致：游戏详情页的「插件」标签。", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)

        Section("回退版本")
        OutlinedButton(onClick = { dialog = PageDialog.Rollback }, enabled = folder != null && !busy) { Text("选择旧版本") }

        Section("诊断")
        folder?.let { current ->
            Text("会话桥日志：${File(current, WoWPaths.LOG).path}", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("游戏日志：${File(current, "${WoWPaths.FLAVOR}/Logs").path}", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            // What decides between the direct Proton launch and DroidDeck's Steam path; see 会话桥日志 for the rest.
            val listed = AddedGames.single(ctx, current.path)
            val scopeId = listed?.let { java.lang.Long.toUnsignedString(it.appId) }
            val noSteam = scopeId?.let { id -> GameEnvironment.gameNoSteam(GameEnvironmentStore.read(ctx), id) }
            val bionicTool = ComponentsManager.protons(ctx)
                .filter { ComponentsManager.bionicTool(it.dir.name) }
                .maxByOrNull { it.dir.name }
            Text(
                "浏览器登录：${if (WoWPrefs.browserLogin(ctx)) "已启用" else "未启用"}；" +
                    "wow-login.txt ${if (File(current, WoWPaths.LOGIN).exists()) "存在" else "不存在"}",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "DroidDeck 已识别：${if (listed != null) "是" else "否"}；NO_STEAM=${if (noSteam == true) "1" else "未设置"}（scope ${scopeId ?: "—"}）",
                fontSize = 12.sp,
                color = if (listed != null && noSteam == true) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
            )
            Text(
                "Bionic Proton：${bionicTool?.dir?.name ?: "未安装"}",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(onClick = { a.onBrowseFiles(current) }) { Text("打开游戏目录") }
            OutlinedButton(
                onClick = {
                    scope.launch {
                        runCatching { withContext(Dispatchers.IO) { WoWDiagnostics.export(current) } }
                            .onSuccess { notice = "诊断已导出：${it.path}"; message = null }
                            .onFailure { message = it.message ?: "无法导出诊断" }
                    }
                },
                enabled = !busy,
            ) { Text("导出诊断 ZIP") }
            Text("ZIP 只含日志、Config.wtf 和 DXVK 输出，不含登录 token。", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }

    when (val open = dialog) {
        null -> Unit
        PageDialog.Targets -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text("选择安装位置") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    StoreInstallRoot.targets(ctx).forEach { target ->
                        TextButton(onClick = {
                            WoWPrefs.setInstallRoot(ctx, target.root.absolutePath)
                            StoresState.install(ctx, installedItem, target.root)
                            dialog = null
                        }) {
                            Text("${target.label} — ${formatBytes(target.freeBytes)} 可用")
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { dialog = null }) { Text("取消") } },
        )
        is PageDialog.Locate -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text("定位已有客户端") },
            text = {
                FolderPicker(
                    roots = locateRoots(ctx),
                    onPick = { picked ->
                        val problem = locateError(ctx, picked)
                        if (problem != null) {
                            message = problem
                        } else {
                            scope.launch {
                                val failure = withContext(Dispatchers.IO) {
                                    runCatching { WoWInstall.adoptExisting(ctx, picked) }.exceptionOrNull()
                                }
                                if (failure != null) {
                                    message = failure.message ?: "无法注册该目录"
                                } else {
                                    refresh++
                                    message = null
                                    dialog = null
                                }
                            }
                        }
                    },
                )
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { dialog = null }) { Text("关闭") } },
        )
        PageDialog.Uninstall -> ConfirmDialog(
            title = "卸载魔兽无限服？",
            text = if (folder != null && WoWPrefs.adoptedFolder(ctx) == folder.path) {
                "该目录是你自己的文件：只移除注册，保留游戏文件、插件和角色数据。"
            } else {
                "只删除客户端与配置，不删除角色数据以外的任何账号信息。"
            },
            confirm = "卸载",
            onDismiss = { dialog = null },
            onConfirm = { uninstall(); dialog = null },
        )
        PageDialog.ResetIdentity -> ConfirmDialog(
            title = "重置机器身份？",
            text = "Battle.net 会把本机当作新电脑，可能需要重新验证。",
            confirm = "重置",
            onDismiss = { dialog = null },
            onConfirm = { WoWIdentity.reset(ctx); refresh++; dialog = null },
        )
        PageDialog.Rollback -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text("回退到旧版本") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    WoWClientDownloader.KNOWN_BUILDS.forEach { build ->
                        TextButton(onClick = {
                            val current = folder
                            if (current != null) {
                                val root = updateRoot()
                                DownloadQueue.enqueue(
                                    ctx,
                                    WoWInstall.entry(ctx, current),
                                ) { WoWInstall.Job(ctx, root, update = true, rollbackTo = build.version) }
                            }
                            dialog = null
                        }) { Text("${build.version}") }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { dialog = null }) { Text("取消") } },
        )
        is PageDialog.Profiles -> ProfilesDialog(
            folder = open.folder,
            running = running,
            onDismiss = { dialog = null },
            onChanged = { refresh++ },
        )
    }
}

private sealed interface PageDialog {
    data object Targets : PageDialog
    data object Locate : PageDialog
    data object Uninstall : PageDialog
    data object ResetIdentity : PageDialog
    data object Rollback : PageDialog
    data class Profiles(val folder: File?) : PageDialog
}

/** Storage the picker browses: the store roots, phone storage and every card DroidDeck can read. */
internal fun locateRoots(context: android.content.Context): List<File> =
    (
        StoreInstallRoot.roots(context) +
            listOf(android.os.Environment.getExternalStorageDirectory()) +
            context.getExternalFilesDirs(null).filterNotNull().map { File(it.absolutePath.substringBefore("/Android/")) }
        ).distinctBy { it.absolutePath }

/**
 * What is wrong with a picked folder, or null when it can be adopted. Anywhere the player can browse is allowed:
 * the folder must hold the client, be writable and map into the Wine prefix, but it no longer has to sit under a
 * store root, so `<phone storage>/WoWForever` or a folder on an SD card is fine.
 */
internal fun locateError(context: android.content.Context, picked: File): String? {
    if (!picked.isDirectory) return "所选路径不是目录"
    if (!WoWInstall.looksLikeClient(picked)) return "该目录缺少 .build.info、Data/ 或 $FLAVOR_CLIENT"
    if (!WoWInstall.writable(picked) || picked.parentFile?.let { !WoWInstall.writable(it) } == true) {
        return "目录不可写，浏览器登录/配置需要写入权限"
    }
    if (AddedGames.guestPath(context, picked) == null) {
        AddedGames.bindFolder(context, picked)
        if (AddedGames.guestPath(context, picked) == null) return "该目录无法映射到 Wine，请选择内部存储或 SD 卡目录"
    }
    return null
}

private val FLAVOR_CLIENT = "${WoWPaths.FLAVOR}/${WoWPaths.EXE}"

@Composable
private fun Header(
    folder: File?,
    check: WoWClientDownloader.VersionCheckResult?,
    checking: Boolean,
    busy: Boolean,
) {
    val colors = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(
            Modifier
                .width(6.dp)
                .height(46.dp)
                .background(Color(0xFFFF9E1A), RoundedCornerShape(3.dp)),
        )
        Column {
            Text(WoWInfiniteBackend.TITLE, fontSize = 22.sp, fontWeight = FontWeight.Bold, color = colors.onSurface)
            val state = when {
                busy -> "正在安装/更新…"
                folder == null -> "未安装 · 原生 ARM64 客户端"
                checking -> "正在检查更新…"
                check == null -> "已安装 · 无法检查更新"
                check.isOutdated -> "已安装 ${check.localVersion} · 可更新到 ${check.remoteVersion}"
                else -> "已安装 ${check.localVersion} · 已是最新"
            }
            Text(state, fontSize = 12.sp, color = colors.onSurfaceVariant)
        }
    }
}

@Composable
private fun Section(title: String) {
    Spacer(Modifier.height(2.dp))
    Text(title, fontSize = 12.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
}

@Composable
private fun ChoiceRow(options: List<Pair<String, String>>, selected: String, enabled: Boolean, onPick: (String) -> Unit) {
    Row(
        Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        options.forEach { (value, label) ->
            OutlinedButton(onClick = { onPick(value) }, enabled = enabled) {
                Text(label, fontSize = 12.sp, fontWeight = if (value == selected) FontWeight.Bold else FontWeight.Normal)
            }
        }
    }
}

@Composable
private fun ConfirmDialog(title: String, text: String, confirm: String, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(text) },
        confirmButton = { TextButton(onClick = onConfirm) { Text(confirm) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
private fun ProfilesDialog(folder: File?, running: Boolean, onDismiss: () -> Unit, onChanged: () -> Unit) {
    if (folder == null) {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("配置方案") },
            text = { Text("先安装客户端，才能保存和切换 WTF 方案。") },
            confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
        )
        return
    }
    var state by remember(folder.path) {
        mutableStateOf(runCatching { WoWProfileStore.load(folder) }.getOrElse { null })
    }
    var error by remember { mutableStateOf<String?>(null) }
    var name by remember { mutableStateOf("") }
    var confirmDelete by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    fun reload() {
        state = runCatching { WoWProfileStore.load(folder) }.getOrElse { null }
        onChanged()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("配置方案") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val current = state
                if (current == null) {
                    Text("方案文件不可读，可稍后重试。", fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                } else {
                    if (current.profiles.isEmpty()) Text("还没有方案。创建第一个方案会接管当前 WTF 设置。", fontSize = 12.sp)
                    current.profiles.forEach { profile ->
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                profile.name + if (profile.id == current.activeId) " · 当前" else "",
                                fontSize = 13.sp,
                                modifier = Modifier.width(180.dp),
                            )
                            Text("插件 ${profile.enabledAddons.size}", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (profile.id != current.activeId) {
                                TextButton(
                                    enabled = !running && !busy,
                                    onClick = {
                                        busy = true
                                        error = runCatching {
                                            WoWProfileStore.activate(folder, profile.id)
                                            WoWConfig.repairBlizzardAddons(WoWPaths.addonsDir(folder))
                                        }.exceptionOrNull()?.message
                                        busy = false
                                        reload()
                                    },
                                ) { Text("切换") }
                            }
                            TextButton(
                                enabled = !running && !busy,
                                onClick = { confirmDelete = profile.id },
                            ) { Text("删除") }
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedTextField(
                            value = name,
                            onValueChange = { name = it },
                            singleLine = true,
                            label = { Text("新方案名称") },
                            modifier = Modifier.width(200.dp),
                        )
                        Button(
                            enabled = !busy && name.isNotBlank(),
                            onClick = {
                                busy = true
                                error = runCatching { WoWProfileStore.create(folder, name) }.exceptionOrNull()?.message
                                busy = false
                                name = ""
                                reload()
                            },
                        ) { Text("创建") }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Switch(
                            checked = current.takeOverBlizzardSettings,
                            onCheckedChange = { on ->
                                WoWProfileStore.setTakeOverBlizzardSettings(folder, on)
                                reload()
                            },
                        )
                        Text("接管 Blizzard 账号同步（关闭时恢复账号级同步）", fontSize = 12.sp)
                    }
                }
                error?.let { Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.error) }
                if (running) Text("游戏运行中不能切换方案。", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
        dismissButton = {},
    )

    val deleteId = confirmDelete
    if (deleteId != null) {
        ConfirmDialog(
            title = "删除方案？",
            text = "只删除该方案的 WTF 快照，当前使用的方案不能被删除。",
            confirm = "删除",
            onDismiss = { confirmDelete = null },
            onConfirm = {
                error = runCatching { WoWProfileStore.delete(folder, deleteId) }.exceptionOrNull()?.message
                confirmDelete = null
                reload()
            },
        )
    }
}

/** Minimal directory browser over the storage roots DroidDeck binds, so the picked folder is really reachable. */
@Composable
private fun FolderPicker(roots: List<File>, onPick: (File) -> Unit) {
    var current by remember { mutableStateOf(roots.firstOrNull() ?: File("/storage/emulated/0")) }
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            roots.forEach { root ->
                TextButton(onClick = { current = root }) { Text(root.name.ifBlank { root.path }, fontSize = 11.sp) }
            }
        }
        Text(current.path, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        current.parentFile?.let { parent ->
            TextButton(onClick = { current = parent }) { Text(".. 上一级") }
        }
        (current.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }?.sortedBy { it.name } ?: emptyList())
            .take(50)
            .forEach { dir ->
                TextButton(onClick = { current = dir }) { Text(dir.name, fontSize = 12.sp) }
            }
        Button(onClick = { onPick(current) }) { Text("选择此目录") }
    }
}
