# DroidDeck 魔兽无限服（原生 ARM64）

把 wow-forever 的「魔兽无限服」启动能力嵌入 DroidDeck 的独立商店入口：安装/更新暴雪官方 Windows
ARM64 客户端（`wowf` / `_forever_`），用 DroidDeck 自己的 ARM64 Proton + gamescope + DXVK 启动，
不搬运 Winlator 容器。

DroidDeck 更新很快，因此上游代码一律不改：全部新增代码放在 `overlay/`，上游只做 28 处带锚点校验的
改动（`anchors.json`），由 `integrate.py` 两阶段应用。上游发版后跑 `update.sh <tag>` 重新嵌入。

## 目录

```
droiddeck-wow/
├── UPSTREAM                  # 基准 tag / commit / tree / helper sha256
├── anchors.json              # 每个插入点的锚点、插入文本、marker、asset 校验
├── integrate.py              # 校验 -> 复制 overlay -> 应用锚点 -> 版本号 -> report
├── build.sh                  # 拉取 pin 的 tag（GitHub 加速站）-> integrate -> gradle
├── update.sh <tag>           # 新 tag：clone -> --check -> 构建 -> 成功后写回 UPSTREAM
├── seams.md                  # 上游新增 Store / when 分支时的补丁顺序
├── overlay/                  # 全部 Kotlin/资源/asset，按上游相对路径放置
│   ├── app/src/main/java/com/droiddeck/launcher/wow/...
│   ├── app/src/main/res/drawable-nodpi/wow_cover.xml, wow_hero.xml
│   └── app/src/main/assets/wow-session-bridge.bin
├── tools/wow-session-bridge/ # helper C 源码 + build.sh + package.sh + chkstk.S（ARM64 栈探测）
└── tests/                    # 移植到 DroidDeck 的 JVM 测试（integrate 复制进 app/src/test）
```

## 首次集成 / 构建

```bash
cd droiddeck-wow
./build.sh                       # 默认 UPSTREAM 的 tag，clone 到 /tmp/DroidDeck-<tag>
# 或指定：./build.sh 0.7.11 /root/build/DroidDeck-0.7.11
```

`GITHUB_MIRROR` 可换加速站（默认 `https://gh-proxy.com/https://github.com`）：

```bash
GITHUB_MIRROR=https://gh-proxy.com/https://github.com ./update.sh 0.8.0
```

`services.gradle.org` 不可达时用本地 Gradle 8.12.1 跳过 wrapper 下载：

```bash
GRADLE_BIN=/opt/gradle-8.12.1/bin/gradle ./build.sh 0.7.11 /root/build/DroidDeck-0.7.11
```

只校验/应用：

```bash
python3 integrate.py --upstream-dir /root/build/DroidDeck-0.7.11 --check
python3 integrate.py --upstream-dir /root/build/DroidDeck-0.7.11 --report
```

`--check` 失败时退出码 2，`integration-report.txt` 列出文件、期望锚点、当前文件片段；**只改
`anchors.json`，不改上游文件**。重复运行是幂等的（`// DD-WOW <marker>` 已存在则跳过）。

版本号：`integrate.py` 把 `versionCode` +1000、`versionName` 加 `-wow`，因此每次上游发版都能覆盖安装，
并与官方签名区分（同包名不同签名，首次需卸载官方版）。

## helper

`tools/wow-session-bridge/package.sh` 用 llvm-mingw（msvcrt）构建，再以 `gzip -n` 打包为
`overlay/app/src/main/assets/wow-session-bridge.bin`（DroidDeck 的发版检查拒绝 APK assets 里出现任何
`MZ` 可执行文件——Windows 程序只允许随 add-on pack 发布；安装时解压到游戏目录）。后缀必须是 `.bin`
而不是 `.gz`：aapt2 会把 `.gz` asset 解压并去掉后缀，裸 PE 又会回到 APK 里。
产物可重复（无 PE 时间戳/ build id）。本仓库 pin 的产物：

```
PE32+ executable (GUI) Aarch64, msvcrt only
gzip sha256 31b0e74bbabcd4e3e5819abed283d7725d5c9086fd149dac34edebe84ca2dd13
```

游戏本身（`Wow-ARM64.exe`）的 stdout/stderr 追加到 `<game>/wow-game.log`，并给子进程设
`DXVK_LOG_PATH=<game>`、`DXVK_LOG_LEVEL=info`、`WINEDEBUG=err+all,+dxgi,+d3d11`：
`DETACHED_PROCESS` 的进程本来没有地方写日志，而 DXVK / wined3d 失败原因只在那里。

客户端需要**纯 ARM64** 的 DXVK。`DroidDeck-Bionic-14.1-r85` 的
`files/lib/wine/dxvk/aarch64-windows/` 实际是 **ARM64EC (0x8664)**，纯 ARM64 进程无法加载
（`ERROR_BAD_EXE_FORMAT (0xC1)`，随后 `No suitable gpu found`）；Wine 自带的 wined3d 又会被客户端判为
`dx11:false`。因此 helper 直接**内置** MSYS2 `clangarm64` 的 **DXVK 3.1.1**（`coff-arm64`）：

- 源文件：`tools/wow-session-bridge/dxvk/{dxgi,d3d11}.dll`，由 `dxvk_blob.S` 以 `.incbin` 编进 helper
  （许可证同目录 `LICENSE`；`overlay/app/src/main/assets/wow-dxvk-LICENSE.txt` 是同一文本，随 APK 发布）；
- 每次启动时 helper 把它们写入 `<prefix>/drive_c/windows/system32/`（大小相同就跳过），并把 prefix 的
  `HKCU\Software\Wine\DllOverrides` 的 `dxgi`/`d3d11` 设为 `native,builtin`；
- 只有写不进去时，才回退 Wine 的 wined3d（并把启动目录/system32 里 machine type 不对的
  `dxgi.dll`/`d3d11.dll` 改名为 `*.x64-broken` 备份）。日志行：`launch: embedded ARM64 DXVK ...`。

路径里带空格也能启动：Android 存储没有 8.3 短名，Wine 的 `GetShortPathNameW` 会原样返回长名，于是
helper 先 `SetCurrentDirectoryW(exe 所在目录)`，再把**裸文件名**（`Wow-ARM64.exe`，无空格）作为
`lpApplicationName` 和命令行首 token 交给 `CreateProcessW`，避免客户端加载器被引号/空格卡住。

`integrate.py` 校验该 sha256（`anchors.json` 的 `assets`）。若本机只有 sysroot 型工具链，`chkstk.S`
提供 ARM64 栈探测（compiler-rt 里同名实现），使 helper 不依赖 libgcc。该 sysroot 的 msvcrt 导入库里
`_crt_atexit` 与 `__imp___msvcrt_exit` 被错写成「序号 0」导入（无名字），Wine 会把它们绑到
unimplemented stub 并让进程 abort（真机日志：`Call from ... to unimplemented function msvcrt.dll.0`）；
`crt_shim.c` 在本镜像里定义这两个符号，导入表只剩具名函数（可用
`llvm-objdump -p <exe> | grep -c '^ *0  $'` 应为 0 复核）。

无参数模式（DroidDeck 使用）：helper 与客户端同目录，读 `wow-login.txt` / `wow-identity.txt`，
写 HKLM 机器身份与 `C:\.windows-serial`，然后启动 `_forever_\Wow-ARM64.exe` 并等待退出。
兼容模式（`helper <request> <game> [args...]`）保留给 wow-forever 的旧脚本。

## 关键行为

| 领域 | 行为 |
|:---|:---|
| 商店入口 | `Store.WOWINFINITE`，独立 chip + **魔兽无限服** 页面；`Store.folder = "WoWForever"`（无空格） |
| 账号 | 本地商店：`StoreAccounts` 只写 `access_token=local` 标记，无登录/登出动作 |
| 安装 | `WowClientDownloader`（HttpURLConnection，无 OkHttp）：build/cdn config → indices → ARM64 客户端 → 最后写 `.build.info`，中断可续装 |
| 更新/回退 | patch server 比对；`KNOWN_BUILDS` 回退；更新失败恢复旧 sidecar |
| 启动 | `StoreLaunch.prepare` 路由到 `WoWLaunch.prepare`：WTF 方案恢复 → Config.wtf → 身份 → helper → 浏览器 SSO；`NoSteamLaunch` 对本商店固定走 `droiddeck-proton-run`，不经过 Steam（`steam.exe` 断言 `steamclient_main.c:375` 即由此而来） |
| 定位已有文件 | 可选手机存储/SD 卡里任意可写、能映射进 Wine 的目录（`.build.info` + `Data/` + `_forever_/Wow-ARM64.exe`）：注册 `AddedExes` 条目与 `wow_forever/adopted_folder`；`/storage/emulated/0/...` 由 `guestPath` 映射成 `/root/Storage/...`，其他卡先 `bindFolder`；卸载只移除注册、保留文件 |
| 运行模式 | 默认 `DroidDeck-Bionic`（`SessionPrefs.nativeUserland=true`，无 proot）：`WoWLaunch.ensureBionic` 写本游戏的 Proton pick，`droiddeck-proton-run` 读 `games.json` 的 `dir` 并用该工具启动；该 pick 已安装时 `SessionActivity` 跳过 DroidDeck 的种子 Proton（`Proton Experimental (ARM64)`，约 398 MB）下载，未安装 Bionic 时页面提示去「组件」页安装（该列表只在「Run without proot」开启时提供 Bionic） |
| 登录 | 浏览器 SSO + loopback bridge（`WoWAuth` + `WoWLoginActivity`），国际服/国服 host，`platform="WinA"`；不保存密码，不清理共用 WebView 的 Cookie；token 已写入注册表但启动失败时，helper 用 `-launcherlogin -uid wowf -d3d11` 重试并在该次启动结束后清掉 token |
| 区域/分辨率 | `Config.wtf` 强制 `gxApi/agentUID/portal/gxFullscreenResolution/gxWindowedResolution`；国服强制 zhCN；分辨率可选「原生」（面板实际像素，实验性） |
| WTF 方案 | `WoWProfileStore`：快照/切换/journal 恢复/路径穿越防护/插件集合；启动前 `applyLaunchPolicy` |
| 插件 | 复用 DroidDeck Addons 标签（`WowAddons.targets` 识别 `_forever_/Interface/AddOns`），安装后按方案重放 `.toc.disabled` |
| 环境 | 每游戏 `PROTON_NO_NTSYNC=1`、`WINEESYNC=0`、`MESA_VK_WSI_PRESENT_MODE=mailbox`、`PULSE_LATENCY_MSEC=144`、`GAMENATIVE_HOSTNAME=<身份>`；散热优先追加 DXVK 缓存/帧队列；帧率上限写 `dxgi.maxFrameRate`；不覆盖玩家自己改过的键 |
| 诊断 | 页面「导出诊断 ZIP」打包 `wow-bridge.log`、`wow-d3dprobe.txt`、`wow-env.txt`、两份 DXVK 日志、`gx.log` 末尾 2 MiB 与 `Config.wtf`；不含 `wow-login.txt`/`wow-identity.txt`/WTF |
| 自动组件 | `WinCompSources.forGame` 对魔兽无限服返回空：原生 ARM64 客户端不需要 VC++/DirectX |
| Steam 快捷方式 | 不发布魔兽无限服快捷方式（否则绕过 `prepare`，SSO 未准备） |
| 自更新 | `UpdateWatch` 在本构建禁用，更新只走 `update.sh` |

## 与计划不同的取舍（已实现，非遗留）

1. **不引入 `wow_strings.xml`**：页面/Activity 用中文常量，避免与上游 32 个语言目录的资源合并和 R 冲突。
2. **封面/头图用 vector drawable**（`android.resource://` URI），不打包第三方 WoW 美术资源。
3. **不镜像侧载目录**（不做 symlink）：`定位已有文件` 接受任何可读可写、能映射进 Wine 的目录：
   手机存储 `/storage/emulated/0/...` 由 `AddedGames.guestPath` 直接映射成 `/root/Storage/...`，
   其他卡先 `AddedGames.bindFolder` 建立 bind；跨 bind 的符号链接在 Wine 里会悬空，所以不用 symlink。
4. **准备失败也会调用 `onReady`**：否则 DroidDeck 停在「正在准备」无法给出错误；失败写日志后由游戏
   自身报错。
5. **不做 `-prepare-only` 备用模式**：只有确认 Session 被挂起时才需要，当前先走「启动即登录」路径。
6. **区域选择优先于已有 `Config.wtf` 的 portal**：商店里选的区域就是登录的 realm list，避免沿用旧安装
   （例如从国服切到国际服后 portal 仍是 CN）。写之前不再参考旧文件。
7. **CI 只做「裸克隆验证」**：`hyylanlian/droiddeck-wow` 的 `build` workflow 克隆 pin 的上游 tag、校验锚点、
   应用 overlay、跑 `:app:compileDebugKotlin` 与 `com.droiddeck.launcher.wow.*` 单测；用锚点加入的
   `-PwowBareClone=true` 跳过上游组件流水线（proot/runtime 预构建只存在于 DroidDeck 自己的 CI）。
   发布 APK 仍应由上游构建流水线在本 overlay 之上构建（见 `seams.md`），而不是裸克隆。

## GitHub CI

- **集成套件仓库 `hyylanlian/droiddeck-wow`**：`build` workflow 在每次推送后克隆 pin 的上游 tag、校验锚点、
  应用 overlay、编译 `:app:compileDebugKotlin` 并运行 `com.droiddeck.launcher.wow.*` 单测
  （43 个测试，0 失败）。用锚点加入的 `-PwowBareClone=true` 跳过上游组件流水线。
- **下载加速**：`tools/fetch-apk.sh` 用 GitHub API 取 artifact 的预签名 blob，再经 `gh-proxy.com`
  前缀下载（`TOKEN=... ./tools/fetch-apk.sh hyylanlian/DroidDeck <run-id>`），比直连快且可断点续传。
- **APK 构建用上游流水线**：把整合后的树推到 `hyylanlian/DroidDeck`（fork）的 `main`，触发上游
  `Build APK` workflow；它负责 proot/runtime/启动器组件的构建与打包。产物 `droiddeck-apk`
  （`Compile and test APK` job 的 artifact）是用上游 testkey 签名的 release APK。
  fork 里 `sign` job 会因缺少上游 `signing-main` 环境密钥而失败，这与本 overlay 无关；
  需要真机安装时用该 artifact，或在本仓库配置自己的 keystore 后重新签名。

## 验证

```bash
python3 -m py_compile integrate.py
python3 integrate.py --upstream-dir <checkout> --check --expect-tree <tree>
python3 integrate.py --upstream-dir <checkout> --report
(cd <checkout> && ./gradlew -PskipRust=true :app:compileDebugKotlin)
(cd <checkout> && ./gradlew -PskipRust=true :app:testDebugUnitTest --tests 'com.droiddeck.launcher.wow.*')
bash tools/wow-session-bridge/verify.sh <aarch64-w64-mingw32-clang>   # 可重复性 + coff-arm64 + 无序号 0 导入
bash tools/wow-session-bridge/package.sh <aarch64-w64-mingw32-clang>   # 构建 + gzip + 打印新 sha256
```

设备端：卸载官方 `com.droiddeck.launcher` 后安装本构建 → 商店 → 魔兽无限服 → 安装/定位 → 关闭浏览器
登录启动一次（helper 日志 `direct launch`）→ 开启浏览器登录启动（`WoWLoginActivity`，日志
`ticket: N bytes`，helper 写 `WEB_TOKEN`）→ 插件/方案/身份/回退。

未在真机验证的项：ARM64 Proton 首次启动、SSO 端到端、CN 网络（网易 host 可达性）。这些依赖真机与网络。
