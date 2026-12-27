/**
 * 去广告 Hook（美化设置开关驱动）
 *
 * 1. 开屏广告根判定（根治「启动页广告」）：Hook 网易云广告模块的 shouldRequestLoadingAdV2
 *    （9.5.90 混淆类 ff0.i#t()，9.6.48 为 ld0.h#u()）返回 false，走官方「VIP 不请求开屏广告」路径，
 *    冷启动开屏/热启动/广告预取一并关闭（详见 hookLoadingAdJudge）。该方法按 DEX 字符串特征定位。
 * 2. 素材层兜底：Hook okhttp3.OkHttpClient.newCall(Request)，把第三方广告素材 CDN
 *    （iadmusicmat/ugdtimg/alicdn 等）请求改写为黑洞地址（https://999.0.0.1/），阻断素材下载。
 *    注意：/eapi/、/xeapi/ 的广告数据接口放行（避免请求失败触发客户端缓存兜底展示），
 *    开屏广告数据走广告模块自建 OkHttpClient、不经过 EAPI 解密拦截器，由上面第 1 条根判定关闭。
 * 3. 兜底拦截旧版开屏 LoadingActivity（仅在有该类时生效）。
 * 4. 清理本地广告缓存目录（启动时执行一次，不阻塞）。
 */
package com.raincat.dolby_beta.hook

import android.content.Context
import android.os.Environment
import com.raincat.dolby_beta.helper.FileHelper
import com.raincat.dolby_beta.helper.SettingHelper
import com.raincat.dolby_beta.hook.common.HookKit
import com.raincat.dolby_beta.utils.LogUtils
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import org.jf.dexlib2.DexFileFactory
import org.jf.dexlib2.dexbacked.DexBackedDexFile
import org.jf.dexlib2.iface.MultiDexContainer
import org.jf.dexlib2.iface.instruction.ReferenceInstruction
import org.jf.dexlib2.iface.reference.StringReference
import java.io.File
import java.lang.reflect.Modifier
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipFile

class AdRemoveHook(
    private val module: XposedModule,
    private val context: Context
) {
    companion object {
        private const val TAG = "AdRemoveHook"
        /** 广告请求黑洞地址：连不上的地址，让广告请求快速失败 */
        private const val AD_BLOCK_URL = "https://999.0.0.1/"
        /**
         * 开屏广告根判定的 DEX 字符串特征：shouldRequestLoadingAdV2 方法体内的日志文案，
         * 混淆包内类名/方法名随版本变化，按该字符串定位（9.5.90 命中 ff0.i#t()，9.6.48 命中 ld0.h#u()）。
         */
        private const val LOADING_AD_JUDGE_FEATURE = "shouldRequestLoadingAdV2"
        /** 开屏广告根判定定位结果缓存文件名前缀（后接 APK 标记，升级 APK 后自动失效） */
        private const val LOADING_AD_JUDGE_CACHE_PREFIX = "ad-judge-"
        /** DEX 并行扫描线程数（按 dex 分任务，控制内存峰值：每个 dex ~10MB） */
        private const val SCAN_THREAD_COUNT = 2

        /** 开屏广告根判定 Hook 是否已安装（onPackageReady 与 attachBaseContext 可能各装一次，需去重） */
        @Volatile
        private var judgeHooked = false
        /** onPackageReady 预扫描线程（比 attachBaseContext 更早启动，争取在冷启动广告判定前完成） */
        @Volatile
        private var preloadThread: Thread? = null
        /** onPackageReady 预扫描结果 */
        @Volatile
        private var preloadResult: Pair<String, String>? = null

        /**
         * 预扫描入口：MainHook.onPackageReady（比 attachBaseContext 更早）调用。
         * 只在「无缓存」时后台并行扫 DEX；有缓存直接返回（后续启动零开销，不创建扫描线程）。
         * @param apkPath 宿主 APK 路径（applicationInfo.sourceDir）
         * @param filesDir 宿主 files 目录（applicationInfo.dataDir + /files），用于判断缓存是否存在
         */
        @JvmStatic
        fun preloadScan(apkPath: String, filesDir: File) {
            if (preloadThread != null) return
            val apk = File(apkPath)
            if (adJudgeCacheFile(apk, filesDir).exists()) return
            preloadThread = Thread(Runnable {
                try {
                    val start = System.currentTimeMillis()
                    val located = locateLoadingAdJudgeMethod(apk)
                    preloadResult = located
                    LogUtils.i("AdRemoveHook: 开屏广告根判定 DEX 扫描完成 - 耗时=${System.currentTimeMillis() - start}ms, 定位=$located")
                } catch (e: Throwable) {
                    LogUtils.w("AdRemoveHook: 开屏广告根判定定位异常 - ${e.message}")
                }
            }, "AdRemove-AdJudgeScan").apply {
                isDaemon = true
                start()
            }
        }

        /** 开屏广告根判定定位结果缓存文件（按 APK 大小+修改时间区分版本） */
        private fun adJudgeCacheFile(apk: File, filesDir: File): File {
            return File(filesDir, LOADING_AD_JUDGE_CACHE_PREFIX + apk.length() + "_" + apk.lastModified())
        }

        /**
         * DEX 字符串特征定位：找方法体内引用日志文案 shouldRequestLoadingAdV2 的无参静态 boolean 方法。
         * 先按字符串池筛出命中的 dex，再只扫描命中的 dex 的方法指令；各 dex 并行扫描。
         * @return Pair(类全名, 方法名)，未找到返回 null
         */
        private fun locateLoadingAdJudgeMethod(apk: File): Pair<String, String>? {
            // 不用 DexFileFactory.loadDexContainer（其 dexEntryNames 在手机上耗时 ~2.5s），
            // 改为 ZipFile 列 dex 名 + loadDexEntry 逐个解析（同 ClassHelper.getCacheClassByZip）
            val names = ZipFile(apk).use { zip ->
                zip.entries().asSequence()
                    .filter { it.name.startsWith("classes") && it.name.endsWith(".dex") }
                    .map { it.name }
                    .toList()
            }
            if (names.isEmpty()) return null
            val result = AtomicReference<Pair<String, String>?>(null)
            val stop = AtomicBoolean(false)
            val latch = CountDownLatch(names.size)
            val pool = Executors.newFixedThreadPool(minOf(names.size, SCAN_THREAD_COUNT)) { r ->
                Thread(r, "AdRemove-AdJudgeScanWorker").apply { isDaemon = true }
            }
            try {
                for (dexName in names) {
                    pool.execute {
                        try {
                            if (!stop.get()) {
                                val located = scanDexForJudge(apk, dexName)
                                if (located != null && stop.compareAndSet(false, true)) {
                                    result.set(located)
                                }
                            }
                        } catch (_: Throwable) {
                            // 单个 dex 解析失败不影响其余
                        } finally {
                            latch.countDown()
                        }
                    }
                }
                latch.await()
            } finally {
                pool.shutdownNow()
            }
            return result.get()
        }

        /** 扫描单个 dex：先字符串池筛，再在命中的 dex 里找目标方法 */
        private fun scanDexForJudge(apk: File, dexName: String): Pair<String, String>? {
            val dex = (DexFileFactory.loadDexEntry(apk, dexName, true, null)
                    as? MultiDexContainer.DexEntry<*>)?.dexFile as? DexBackedDexFile ?: return null
            // 先按字符串池筛掉不含特征串的 dex，只对命中的 dex 扫描方法指令
            if (dex.stringSection.none { it.contains(LOADING_AD_JUDGE_FEATURE) }) return null
            for (classDef in dex.classes) {
                for (method in classDef.methods) {
                    // 目标为无参静态 boolean 方法
                    if (method.parameterTypes.isNotEmpty() || method.returnType != "Z") continue
                    if (!Modifier.isStatic(method.accessFlags)) continue
                    val impl = method.implementation ?: continue
                    for (insn in impl.instructions) {
                        if (insn !is ReferenceInstruction) continue
                        val ref = insn.reference
                        if (ref is StringReference && ref.string.contains(LOADING_AD_JUDGE_FEATURE)) {
                            val className = classDef.type.removePrefix("L").removeSuffix(";").replace('/', '.')
                            return Pair(className, method.name)
                        }
                    }
                }
            }
            return null
        }
    }

    init {
        try {
            HookKit.init(module, context)
            hookAdUrlBlock()
            hookLoadingAdJudge()
            hookLegacyLoadingActivity()
            deleteAdCache()
            LogUtils.i("$TAG: 去广告 Hook 初始化完成（开关运行时生效）")
        } catch (e: Throwable) {
            LogUtils.e("$TAG: 初始化失败 - ${e.message}")
        }
    }

    /** 去广告开关当前是否启用（运行时判断，切换即时生效） */
    private fun adEnabled(): Boolean = SettingHelper.getInstance().isEnable(SettingHelper.beauty_ad_key)

    /**
     * 开屏广告根判定 Hook（根治「启动页广告」）。
     *
     * 9.5.90 的启动页（loading）广告由广告模块自建 OkHttpClient 请求
     * POST /eapi/ad/loading/current（LoadingAdManager → module.ad.b.b0），不经过 EAPI 解密拦截器
     * interceptor.s，EAPIHook 的响应剥离拦不到它；且 /eapi/ad/ 原先在 AdRemoveHook 里按规则放行。
     *
     * 真正的总开关是 shouldRequestLoadingAdV2（9.5.90 混淆类 ff0.i#t()，9.6.48 为 ld0.h#u()，
     * 逻辑：!isVip || configOpened）：返回 false 即官方「VIP 不请求开屏广告」路径
     * ——不请求、不展示、直接进主页。冷启动 T/C 两组判定（r60.l.x / LoadingManager.k0）、
     * 热启动（LoadingAdManager.H）、广告预取开关（module.ad.b$l/$m）都经此判定，一处关闭覆盖全部开屏/回前台广告。
     *
     * 该方法在混淆包内、类名方法名随版本变化：按方法体内日志文案（shouldRequestLoadingAdV2）
     * 做 DEX 字符串特征定位；定位结果按 APK 标记缓存到内部 filesDir，二次启动直接读取（毫秒级）。
     * 首次/升级后无缓存时，由 onPackageReady 的 preloadScan 提前并行扫描，本方法只等它结束就 hook
     * （未预扫描时自行扫描兜底）。
     */
    private fun hookLoadingAdJudge() {
        val apk = File(context.applicationInfo.sourceDir)
        val cacheFile = adJudgeCacheFile(apk, context.filesDir)
        var cached = readAdJudgeCache(cacheFile)
        if (cached == null) {
            // 兼容旧版缓存在外部 files 目录的情况，命中后迁移到内部目录
            // （内部目录才能在 onPackageReady 阶段只知道 dataDir 时判断缓存存在，有缓存就不启动扫描）
            val extDir = context.getExternalFilesDir(null)
            if (extDir != null) {
                val legacy = readAdJudgeCache(adJudgeCacheFile(apk, extDir))
                if (legacy != null) {
                    cached = legacy
                    writeAdJudgeCache(cacheFile, legacy.first, legacy.second)
                }
            }
        }
        if (cached != null) {
            applyLoadingAdJudgeHook(cached.first, cached.second)
            return
        }
        // 首次安装/网易云升级后无缓存：等 onPackageReady 预扫描结果（未预扫描时自行扫描兜底）
        Thread(Runnable {
            try {
                val preThread = preloadThread
                val located = if (preThread != null) {
                    preThread.join()
                    preloadResult
                } else {
                    locateLoadingAdJudgeMethod(apk)
                }
                if (located == null) {
                    LogUtils.w("$TAG: 开屏广告根判定定位失败（未匹配到特征串 $LOADING_AD_JUDGE_FEATURE）")
                    return@Runnable
                }
                writeAdJudgeCache(cacheFile, located.first, located.second)
                applyLoadingAdJudgeHook(located.first, located.second)
            } catch (e: Throwable) {
                LogUtils.w("$TAG: 开屏广告根判定定位异常 - ${e.message}")
            }
        }, "AdRemove-AdJudgeHook").apply { isDaemon = true }.start()
    }

    /** 安装开屏广告根判定 Hook：命中时直接返回 false（去广告开关关闭时放行）；重复调用直接忽略 */
    @Synchronized
    private fun applyLoadingAdJudgeHook(className: String, methodName: String) {
        if (judgeHooked) return
        val clazz = HookKit.findClass(className) ?: run {
            LogUtils.w("$TAG: 开屏广告根判定类不存在 - $className")
            return
        }
        val method = HookKit.findMethod(
            clazz, methodName, emptyArray(), Boolean::class.javaPrimitiveType, true
        ) ?: run {
            LogUtils.w("$TAG: 开屏广告根判定方法不存在 - $className#$methodName")
            return
        }
        // 仅在首次调用时输出日志，避免每次启动流程都刷屏
        val logged = AtomicBoolean(false)
        module.hook(method).intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                if (!adEnabled()) return chain.proceed()
                if (logged.compareAndSet(false, true)) {
                    LogUtils.i("$TAG: 开屏广告根判定生效 - $className#$methodName 返回 false")
                }
                return false
            }
        })
        judgeHooked = true
        LogUtils.i("$TAG: 开屏广告根判定 hook 成功 - $className#$methodName")
    }

    private fun readAdJudgeCache(file: File): Pair<String, String>? {
        return try {
            if (!file.exists()) return null
            val lines = file.readLines()
            if (lines.size < 2) return null
            Pair(lines[0], lines[1])
        } catch (e: Throwable) {
            null
        }
    }

    private fun writeAdJudgeCache(file: File, className: String, methodName: String) {
        try {
            file.writeText(className + "\n" + methodName)
        } catch (e: Throwable) {
            LogUtils.w("$TAG: 开屏广告根判定缓存写入失败 - ${e.message}")
        }
    }

    /**
     * Hook okhttp3.OkHttpClient.newCall(Request) - 把命中广告特征的请求 URL 改为黑洞地址。
     * 9.5.81 中 OkHttpClient / Request / newCall 均为明文（非混淆），直接按名反射。
     */
    private fun hookAdUrlBlock() {
        val clientClazz = HookKit.findClass("okhttp3.OkHttpClient") ?: run {
            LogUtils.w("$TAG: 未找到 okhttp3.OkHttpClient")
            return
        }
        // newCall(okhttp3.Request)
        val requestClazz = HookKit.findClass("okhttp3.Request") ?: return
        val newCall = HookKit.findMethod(clientClazz, "newCall", arrayOf(requestClazz)) ?: run {
            LogUtils.w("$TAG: 未找到 OkHttpClient.newCall")
            return
        }
        newCall.isAccessible = true
        module.hook(newCall).intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                // 去广告开关关闭时不拦截（运行时生效，无需重启）
                if (!adEnabled()) return chain.proceed()
                val args = chain.args
                if (args.isNotEmpty() && args[0] != null) {
                    val request = args[0]
                    try {
                        // request.url() -> okhttp3.HttpUrl
                        val urlObj = callUrl(request)
                        val urlStr = urlObj?.toString()
                        if (!urlStr.isNullOrEmpty()) {
                            // 拦截：命中广告特征则改写为黑洞地址
                            if (shouldBlock(urlStr)) {
                                val newRequest = rebuildRequest(request, urlObj)
                                if (newRequest != null) {
                                    args[0] = newRequest
                                    LogUtils.i("$TAG: 已拦截广告请求 -> $urlStr")
                                }
                            }
                        }
                    } catch (e: Throwable) {
                        // 解析失败放行，避免影响正常请求
                    }
                }
                return chain.proceed(args.toTypedArray())
            }
        })
        LogUtils.i("$TAG: 成功 hook OkHttpClient.newCall")
    }

    /** 反射调用 request.url() */
    private fun callUrl(request: Any): Any? {
        var cur: Class<*>? = request.javaClass
        while (cur != null) {
            try {
                val m = cur.getDeclaredMethod("url")
                m.isAccessible = true
                return m.invoke(request)
            } catch (_: NoSuchMethodException) {
                cur = cur.superclass
            }
        }
        return null
    }

    /** request.newBuilder().url(AD_BLOCK_URL).build() */
    private fun rebuildRequest(request: Any, urlObj: Any): Any? {
        return try {
            val builder = request.javaClass.getMethod("newBuilder").invoke(request)
            val urlBuilderClazz = builder.javaClass
            // okhttp4 Request.Builder.url(String) 存在；优先尝试，失败退回 url(HttpUrl)
            val builder2 = try {
                val mUrlStr = urlBuilderClazz.getMethod("url", String::class.java)
                mUrlStr.invoke(builder, AD_BLOCK_URL)
            } catch (_: NoSuchMethodException) {
                val mUrlHttp = urlBuilderClazz.getMethod("url", urlObj.javaClass)
                mUrlHttp.invoke(builder, urlObj)
            }
            builder2.javaClass.getMethod("build").invoke(builder2)
        } catch (e: Throwable) {
            LogUtils.w("$TAG: 重建广告请求失败 - ${e.message}")
            null
        }
    }

    /** 判断 URL 是否命中素材广告特征（去广告开启时生效） */
    private fun shouldBlock(url: String): Boolean {
        // 广告素材专用域名（iad 前缀 = Internet AD）：开屏图片/视频素材，即便属 music.126.net 也拦截
        if (url.contains("iadmusicmat")) return true
        // 网易自身 CDN/资源放行（封面/头像/歌词图等，p*/d*/m*.music.126.net）
        if (url.contains("music.126.net")) return false
        if (url.contains("999.0.0.1")) return false
        // EAPI/XEAPI 广告"数据接口"放行（由 EAPIHook 置空响应处理，避免请求失败触发本地缓存兜底展示）
        if ((url.contains("/eapi/") || url.contains("/xeapi/"))
            && (url.contains("/ad/") || url.contains("comment/feed/inserted/resources/combined")
                || url.contains("comment/banner/get") || url.contains("resource-exposure/config"))) return false
        // 第三方广告素材 CDN：广点通/优量汇（ugdtimg）、阿里妈妈（alicdn/alibabausercontent）、京东（360buyimg）等
        return url.contains("ugdtimg.com") || url.contains("ossgw.alicdn.com")
            || url.contains("a1.alibabausercontent.com") || url.contains("360buyimg.com")
            || url.contains("miaozhen.com") || url.contains("reachmax.cn")
            || url.contains("im-x.jd.com") || url.contains("gdt.qq.com")
            || url.contains("admob") || url.contains("ads.qq.com")
            || url.contains("appcloud2") || url.contains("/advert")
            || url.contains("admaterial")
    }

    /** 旧版开屏 LoadingActivity 兜底（findClassIfExists，无该类则忽略） */
    private fun hookLegacyLoadingActivity() {
        val clazz = HookKit.findClass("com.netease.cloudmusic.activity.LoadingActivity") ?: return
        val bundle = HookKit.findClass("android.os.Bundle") ?: return
        val onCreate = HookKit.findMethod(clazz, "onCreate", arrayOf(bundle)) ?: return
        onCreate.isAccessible = true
        module.hook(onCreate).intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                // 去广告开关关闭时放行
                if (!adEnabled()) return chain.proceed()
                return try {
                    val activity = chain.thisObject as? android.app.Activity
                    activity?.finish()
                    null
                } catch (e: Throwable) {
                    null
                }
            }
        })
        LogUtils.i("$TAG: 已兜底拦截 LoadingActivity")
    }

    /** 删除本地广告缓存目录（异步，不阻塞启动），按实际包名自适应 */
    private fun deleteAdCache() {
        Thread(Runnable {
            // 仅去广告开启时清理（异步线程内再判一次，避免竞态）
            if (!adEnabled()) return@Runnable
            try {
                val base = Environment.getExternalStorageDirectory().absolutePath
                val pkg = context.packageName
                // 应用私有 cache/Ad（标准版、精简版等按包名不同）
                FileHelper.deleteDirectory("$base/Android/data/$pkg/cache/Ad")
                // 历史外部目录：标准版 /netease/cloudmusic/Ad，精简版 /netease/cloudmusic/lite/Ad
                FileHelper.deleteDirectory("$base/netease/cloudmusic/Ad")
                FileHelper.deleteDirectory("$base/netease/cloudmusic/lite/Ad")
                // 注：网易云 files/Cache（Fresco 磁盘缓存，6GB+）不在此清理——
                // 广告素材已由 EAPIHook 剥离数据接口（ad/loading、comment/feed）从源头阻断，
                // 无需频繁清空大缓存影响正常图片体验。
            } catch (e: Throwable) {
                LogUtils.w("$TAG: 清理广告缓存失败 - ${e.message}")
            }
        }, "AdRemove-CacheCleaner").apply { isDaemon = true }.start()
    }
}
