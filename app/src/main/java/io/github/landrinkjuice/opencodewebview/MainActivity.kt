package io.github.landrinkjuice.opencodewebview

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.net.Uri
import android.provider.MediaStore
import android.os.Bundle
import android.util.Base64
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebChromeClient.FileChooserParams
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 单页 WebView 壳：只做一件事——把 Opencode 的网页面板原样显示出来。
 *
 * 启停由 Eta 负责，这里既不启动也不停止任何进程，只连一个固定地址。
 * 因此壳子不需要知道 token：Opencode 的登录态靠官方 pairing 一次换 400 天的 session token（localStorage，按 origin）。
 *
 * 连不上时给出可操作的提示，而不是白屏——白屏是这类壳子最糟糕的失败形态。
 */
class MainActivity : ComponentActivity() {

    private var webView: WebView? = null

    /** 加载状态：决定盖在 WebView 上是进度条还是错误页。 */
    private var loadState by mutableStateOf<LoadState>(LoadState.Loading)
    private var progress by mutableStateOf(0f)

    /** 首次设置：还没存过 Opencode 的登录密码时先走这屏。 */
    private var setupRequired by mutableStateOf(true)
    private var setupError by mutableStateOf<String?>(null)
    /** 第一次要打开的地址：配好对时是 /auth/connect/<code>，否则就是面板根地址。 */
    private var initialUrl by mutableStateOf(PANEL_URL)

    /**
     * 页面当前是不是深色主题。
     *
     * Opencode 的主题跟着 prefers-color-scheme 走，
     * 壳子的系统栏与底色必须跟着它走，否则就会出现「深色页面 + 白色状态栏」。
     * 页面把主题写在 `body[data-ds-dark-theme]` 上，这里读它。
     */
    private var pageDark by mutableStateOf(true)

    /** WebView 的文件选择回调：`<input type="file">` 会走到这里。 */
    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null

    /** 这次文件选择如果走了拍照，结果不在 data 里，而是在这里。 */
    private var pendingCameraUri: Uri? = null

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val callback = fileChooserCallback
        fileChooserCallback = null
        if (callback == null) return@registerForActivityResult
        val cameraUri = pendingCameraUri
        pendingCameraUri = null
        if (result.resultCode != RESULT_OK) {
            callback.onReceiveValue(null)
            return@registerForActivityResult
        }
        val data = result.data
        val clip = data?.clipData
        val uris: Array<Uri> = when {
            clip != null -> Array(clip.itemCount) { index -> clip.getItemAt(index).uri }
            data?.data != null -> arrayOf(data.data!!)
            // 拍照：相机把图写到 EXTRA_OUTPUT，回调里没有 data。
            cameraUri != null -> arrayOf(cameraUri)
            else -> emptyArray()
        }
        callback.onReceiveValue(uris)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 构造期读 resources 不可靠（Activity 尚未 attach）；到 onCreate 再取系统夜间模式兜底。
        pageDark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        setupRequired = getSharedPreferences(SHELL_PREFS, MODE_PRIVATE)
            .getString(KEY_SERVER_PASSWORD, null).isNullOrEmpty()
        enableEdgeToEdge()
        setContent {
            // 壳子自身的配色只用来填系统栏与加载/错误页，真正的界面在 WebView 里。
            MaterialTheme(
                colorScheme = if (pageDark) darkColorScheme() else lightColorScheme(),
            ) {
                val scope = rememberCoroutineScope()
                LaunchedEffect(pageDark) {
                    // 系统栏图标颜色跟着页面主题走，避免深色页面配深色图标。
                    WindowCompat.getInsetsController(window, window.decorView).apply {
                        isAppearanceLightStatusBars = !pageDark
                        isAppearanceLightNavigationBars = !pageDark
                    }
                }
                if (setupRequired) {
                    SetupScreen(
                        error = setupError,
                        onSubmit = { password ->
                            scope.launch {
                                setupError = null
                                runCatching { pairAndGetConnectUrl(password) }
                                    .onSuccess { url ->
                                        getSharedPreferences(SHELL_PREFS, MODE_PRIVATE).edit()
                                            .putString(KEY_SERVER_PASSWORD, password).apply()
                                        initialUrl = url
                                        loadState = LoadState.Loading
                                        progress = 0f
                                        setupRequired = false
                                    }
                                    .onFailure { setupError = it.message ?: "连接失败" }
                            }
                        },
                    )
                } else {
                    Scaffold(
                        containerColor = MaterialTheme.colorScheme.background,
                    ) { padding ->
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(padding),
                        ) {
                            OpencodeWebView(
                                onCreated = { created ->
                                    webView = created
                                    created.loadUrl(initialUrl)
                                },
                                onProgress = { progress = it },
                                onStateChange = { state ->
                                    loadState = state
                                    // 配对链接用过即废：一旦页面加载完就换回根地址供重试/刷新用。
                                    if (state == LoadState.Ready) initialUrl = PANEL_URL
                                },
                                onThemeChange = { pageDark = it },
                            )
                            when (val state = loadState) {
                                LoadState.Loading -> LoadingBar(progress)
                                is LoadState.Failed -> ErrorOverlay(
                                    reason = state.reason,
                                    onRetry = {
                                        loadState = LoadState.Loading
                                        progress = 0f
                                        webView?.loadUrl(initialUrl)
                                    },
                                )
                                LoadState.Ready -> Unit
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        // WebView 必须显式销毁，否则它会一直持有 Activity 并漏掉整个页面树。
        webView?.let { view ->
            (view.parent as? ViewGroup)?.removeView(view)
            view.destroy()
        }
        webView = null
        super.onDestroy()
    }

    @Composable
    private fun OpencodeWebView(
        onCreated: (WebView) -> Unit,
        onProgress: (Float) -> Unit,
        onStateChange: (LoadState) -> Unit,
        onThemeChange: (Boolean) -> Unit,
    ) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { context ->
                createWebView(context, onProgress, onStateChange, onThemeChange).also(onCreated)
            },
        )
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(
        context: Context,
        onProgress: (Float) -> Unit,
        onStateChange: (LoadState) -> Unit,
        onThemeChange: (Boolean) -> Unit,
    ): WebView = WebView(context).apply {
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
        settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true // Opencode 的登录态与会话偏好存在 localStorage，必须开
            databaseEnabled = true
            // 固定 origin 才能让 localStorage 长期有效：这里不启用 file:// 访问。
            allowFileAccess = false
            // 文件选择返回的是 content:// URI，这个开关必须开（默认 true，上一版误设成了 false）。
            allowContentAccess = true
            mediaPlaybackRequiresUserGesture = false
            useWideViewPort = true
            loadWithOverviewMode = false
            builtInZoomControls = false
            displayZoomControls = false
            // 不改 UA：Opencode 的界面也会看 UA，多一个后缀可能换一套布局。
        }
        // WebView 默认白底，深色页面加载前会闪一下白；透明后露出壳子的主题底色。
        setBackgroundColor(android.graphics.Color.TRANSPARENT)
        // cookie 必须持久化：登录态存在 localStorage / cookie，重启 App 后还要用。
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest,
            ): Boolean {
                val url = request.url
                // 回环地址留在壳内；其它链接（文档、GitHub 等）交给系统浏览器，
                // 免得把壳子变成一个没有地址栏、退不回去的浏览器。
                return if (isPanelUrl(url)) {
                    false
                } else {
                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, url)) }
                    true
                }
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                onStateChange(LoadState.Loading)
            }

            override fun onPageFinished(view: WebView, url: String?) {
                onProgress(1f)
                onStateChange(LoadState.Ready)
                // 页面自己决定主题；读 body 上的标记并持续观察它变化。
                view.evaluateJavascript(READ_THEME_JS) { value ->
                    // evaluateJavascript 的字符串结果会带 JSON 引号（"true"），要脱掉再比。
                    onThemeChange(value?.trim('"') == "true")
                }
                view.evaluateJavascript(OBSERVE_THEME_JS, null)
            }

            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: android.webkit.WebResourceError,
            ) {
                // 只处理主文档的失败；子资源失败不该把整页判成打不开。
                if (!request.isForMainFrame) return
                onStateChange(
                    LoadState.Failed(
                        reason = error.description?.toString()?.takeIf { it.isNotBlank() }
                            ?: "无法连接 ${PANEL_URL}",
                    ),
                )
            }

            override fun onReceivedHttpError(
                view: WebView,
                request: WebResourceRequest,
                errorResponse: WebResourceResponse,
            ) {
                if (!request.isForMainFrame) return
                onStateChange(
                    LoadState.Failed(
                        reason = "面板返回 HTTP ${errorResponse.statusCode}",
                    ),
                )
            }
        }
        webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                onProgress(newProgress / 100f)
            }

            /**
             * 让 `<input type="file">` 真正弹出系统选择器。
             *
             * WebView 默认不处理文件选择，点了没反应——用户会以为「只能 @ 引用文件」。
             */
            override fun onShowFileChooser(
                webView: WebView,
                resultCallback: ValueCallback<Array<Uri>>,
                fileChooserParams: FileChooserParams,
            ): Boolean {
                fileChooserCallback?.onReceiveValue(null)
                fileChooserCallback = resultCallback
                pendingCameraUri = null
                return try {
                    val pick = fileChooserParams.createIntent()
                    // Chrome 的文件选择器不管 accept 都会带「相机」入口，照它学：总是加。
                    // Opencode 的输入框 accept 也可能是空的，跟 Chrome 学：总是加。
                    val camera = cameraIntent(webView.context)
                    val chooser = if (camera == null) {
                        pick
                    } else {
                        Intent.createChooser(pick, null).apply {
                            putExtra(Intent.EXTRA_INITIAL_INTENTS, arrayOf(camera))
                        }
                    }
                    fileChooserLauncher.launch(chooser)
                    true
                } catch (_: ActivityNotFoundException) {
                    fileChooserCallback = null
                    pendingCameraUri = null
                    resultCallback.onReceiveValue(null)
                    false
                }
            }

            /** 页面主题变化时通过 console 记号通知壳子（不引 JS 桥）。 */
            override fun onConsoleMessage(message: android.webkit.ConsoleMessage): Boolean {
                val text = message.message()
                if (text.startsWith(THEME_MARKER)) {
                    onThemeChange(text.removePrefix(THEME_MARKER) == "dark")
                }
                return false
            }
        }
        onStateChange(LoadState.Loading)
    }

    /**
     * 构造「拍照」Intent：照片写到 cacheDir/camera 下，经 FileProvider 授权给相机 App。
     *
     * 不声明 CAMERA 权限：ACTION_IMAGE_CAPTURE 由相机 App 自己拍，本 App 只接收文件，
     * 声明了反而要先做运行时授权。
     */
    private fun cameraIntent(context: Context): Intent? {
        val dir = File(context.cacheDir, "camera").apply { mkdirs() }
        val file = File(dir, "shot-${System.currentTimeMillis()}.jpg")
        val uri = runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        }.getOrNull() ?: return null
        val intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
            putExtra(MediaStore.EXTRA_OUTPUT, uri)
            addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            clipData = ClipData.newRawUri("", uri)
        }
        if (intent.resolveActivity(context.packageManager) == null) return null
        pendingCameraUri = uri
        return intent
    }

    private fun isPanelUrl(uri: Uri): Boolean {
        val host = uri.host ?: return false
        return host == "127.0.0.1" || host == "localhost" || host == "[::1]" || host == "::1"
    }

    /**
     * 加载中只画顶部一条细进度条。
     *
     * 可以不再自绘转圈：Opencode 页面自己也有加载屏，
     * 两个转圈叠在一起会撞。页面自己会报加载状态，壳子只留顶上的细条。
     */
    @Composable
    private fun BoxScope.LoadingBar(progress: Float) {
        AnimatedVisibility(visible = progress in 0.01f..0.99f, modifier = Modifier.align(Alignment.TopCenter)) {
            LinearProgressIndicator(
                progress = { progress },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }

    /** 打不开：说清连的是哪个地址、下一步该做什么。 */
    @Composable
    private fun ErrorOverlay(reason: String, onRetry: () -> Unit) {
        Surface(modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(32.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = stringResource(R.string.error_title),
                    style = MaterialTheme.typography.titleLarge,
                    textAlign = TextAlign.Center,
                )
                Text(
                    text = reason,
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(top = 12.dp),
                )
                Text(
                    text = stringResource(R.string.error_hint, PANEL_URL),
                    style = MaterialTheme.typography.bodySmall,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(top = 20.dp),
                )
                Button(onClick = onRetry, modifier = Modifier.padding(top = 24.dp)) {
                    Icon(imageVector = Icons.Default.Refresh, contentDescription = null)
                    Text(
                        text = stringResource(R.string.retry),
                        modifier = Modifier.padding(start = 8.dp),
                    )
                }
            }
        }
    }

    /**
     * 首次设置：输入 Opencode 的登录密码。
     *
     * 密码来自 Eta：Linux 工具环境 → Opencode 那一行的「复制密码」。
     * 拿到密码后走 Opencode 官方的 pairing：POST /api/pair → /auth/connect/<code>。
     */
    @Composable
    private fun SetupScreen(error: String?, onSubmit: (String) -> Unit) {
        var value by remember { mutableStateOf("") }
        Surface(modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(32.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text("连接 Opencode", style = MaterialTheme.typography.titleLarge)
                Text(
                    "第一次使用：把 Eta「Linux 工具环境 → Opencode → 复制密码」里的密码粘贴到这里。",
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(top = 12.dp),
                )
                OutlinedTextField(
                    value = value,
                    onValueChange = { value = it },
                    label = { Text("登录密码") },
                    singleLine = true,
                    modifier = Modifier.padding(top = 20.dp),
                )
                if (error != null) {
                    Text(
                        error,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(top = 12.dp),
                    )
                }
                Button(
                    onClick = { onSubmit(value.trim()) },
                    enabled = value.isNotBlank(),
                    modifier = Modifier.padding(top = 20.dp),
                ) {
                    Text("连接")
                }
            }
        }
    }

    /**
     * 用 Opencode 的官方 pairing 换免登录入口：
     * POST /api/pair（Basic opencode:<密码>）→ {code} → /auth/connect/<code>。
     */
    private suspend fun pairAndGetConnectUrl(password: String): String = withContext(Dispatchers.IO) {
        val conn = (URL("${PANEL_URL}api/pair").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 5_000
            readTimeout = 5_000
            setRequestProperty(
                "Authorization",
                "Basic " + Base64.encodeToString("opencode:$password".toByteArray(), Base64.NO_WRAP),
            )
        }
        try {
            val status = conn.responseCode
            if (status == 401) throw IllegalStateException("密码不对")
            if (status != 200) throw IllegalStateException("Opencode 返回 HTTP $status")
            val body = conn.inputStream.bufferedReader().readText()
            val code = Regex("\"code\"\\s*:\\s*\"([^\"]+)\"").find(body)?.groupValues?.get(1)
                ?: throw IllegalStateException("Opencode 没有返回配对码")
            "${PANEL_URL}auth/connect/$code"
        } catch (e: java.net.ConnectException) {
            throw IllegalStateException("连不上 Opencode：请先在 Eta 的 Linux 工具环境里打开 Opencode")
        } catch (e: java.net.SocketTimeoutException) {
            throw IllegalStateException("连接 Opencode 超时：请确认已在 Eta 里打开 Opencode")
        } catch (e: java.io.IOException) {
            throw IllegalStateException("连接 Opencode 失败：${e.message ?: e.javaClass.simpleName}")
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        /**
         * Opencode 面板地址。端口由 Eta 固定为 4096；启停全在 Eta 侧，壳子只连不管。
         * 换端口时这里和 Eta 的 `OpenCodeRuntimeManager.PANEL_PORT` 要一起改。
         */
        private const val PANEL_URL = "http://127.0.0.1:4096/"

        /** 壳子自己的 SharedPreferences：只存首次输入的 Opencode 登录密码。 */
        private const val SHELL_PREFS = "opencode_shell"
        private const val KEY_SERVER_PASSWORD = "server_password"

        /** Opencode 的界面跟 prefers-color-scheme 走，直接问 matchMedia。 */
        private const val READ_THEME_JS =
            "(function(){return window.matchMedia('(prefers-color-scheme: dark)').matches})()"

        /** 系统主题变化时通过 console 记号告诉壳子。 */
        private const val OBSERVE_THEME_JS = """
            (function(){
              if (window.__opencodeShellThemeHooked) return;
              window.__opencodeShellThemeHooked = true;
              var mq = window.matchMedia('(prefers-color-scheme: dark)');
              var report = function(){ console.log('OPENCODE_THEME:' + (mq.matches ? 'dark' : 'light')); };
              report();
              mq.addEventListener('change', report);
            })();
        """

        private const val THEME_MARKER = "OPENCODE_THEME:"
    }
}

/** WebView 的加载状态。 */
private sealed interface LoadState {
    data object Loading : LoadState
    data object Ready : LoadState
    data class Failed(val reason: String) : LoadState
}
