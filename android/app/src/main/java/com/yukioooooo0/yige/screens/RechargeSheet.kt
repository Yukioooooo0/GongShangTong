package com.yukioooooo0.yige.screens

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Message
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.yukioooooo0.yige.data.AppLog
import com.yukioooooo0.yige.data.AppState
import com.yukioooooo0.yige.data.RechargeCheckout
import com.yukioooooo0.yige.data.RechargeGateway
import com.yukioooooo0.yige.data.userFacingMessage
import com.yukioooooo0.yige.ui.ConfirmAlert
import com.yukioooooo0.yige.ui.InfoAlert
import com.yukioooooo0.yige.ui.LocalTokens
import com.yukioooooo0.yige.ui.PrimaryButton
import com.yukioooooo0.yige.ui.formatMoney
import java.math.BigDecimal
import java.net.URLEncoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val RECHARGE_PRESETS = listOf(10, 20, 50, 100)

/**
 * 校园卡充值（只走银盛 H5）：选金额 → 居中确认 → 下单 → WebView 收银台
 * （alipays:// 等外部 scheme 交系统打开）→ 返回后刷新余额核对到账。
 * 入口只在已登录时显示（首页余额旁、生活页校园卡卡片）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RechargeSheet(state: AppState, onDismiss: () -> Unit) {
    val t = LocalTokens.current
    val scope = rememberCoroutineScope()

    var gateway by remember { mutableStateOf<RechargeGateway?>(null) }
    var loadingGateway by remember { mutableStateOf(true) }
    var gatewayError by remember { mutableStateOf<String?>(null) }

    var selectedPreset by remember { mutableIntStateOf(-1) } // 不预选，与 iOS 一致
    var customText by remember { mutableStateOf("") }
    var useCustom by remember { mutableStateOf(false) }

    var showConfirm by remember { mutableStateOf(false) }
    var creating by remember { mutableStateOf(false) }
    var checkout by remember { mutableStateOf<RechargeCheckout?>(null) }
    var checkoutAmount by remember { mutableStateOf(0.0) }
    var balanceBefore by remember { mutableStateOf<Double?>(null) }
    var verifying by remember { mutableStateOf(false) }
    var alertMessage by remember { mutableStateOf<String?>(null) }
    var resultTitle by remember { mutableStateOf<String?>(null) }
    var resultMessage by remember { mutableStateOf<String?>(null) }
    var externalAppOpened by remember { mutableStateOf(false) }
    var autoChecking by remember { mutableStateOf(false) }

    val amount: Double? = if (useCustom) {
        customText.toDoubleOrNull()
    } else if (selectedPreset in RECHARGE_PRESETS.indices) {
        RECHARGE_PRESETS[selectedPreset].toDouble()
    } else {
        null
    }
    val amountIsValid = amount != null && amount > 0 && amount <= 10000
    val amountText: String? = amount?.let {
        // opfare 是元的字符串：10 / 50.5，不带多余的尾随零。
        BigDecimal.valueOf(it).stripTrailingZeros().toPlainString()
    }

    var gatewayLoadStarted by remember { mutableStateOf(false) }
    fun loadGateway() {
        if (loadingGateway && gatewayLoadStarted) return
        gatewayLoadStarted = true
        loadingGateway = true
        gatewayError = null
        scope.launch {
            try {
                gateway = state.rechargeGateway()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                gatewayError = e.userFacingMessage()
            } finally {
                loadingGateway = false
            }
        }
    }

    LaunchedEffect(Unit) { loadGateway() }

    // 付完返回：关收银台后刷新余额核对，渠道回调可能有延迟，多查两次。
    fun finishCheckoutAndVerify() {
        checkout = null
        externalAppOpened = false
        if (verifying) return
        verifying = true
        val before = balanceBefore
        val paid = checkoutAmount
        scope.launch {
            var arrived = false
            var latestTotal: Double? = null
            for (attempt in 0..2) {
                if (attempt > 0) delay(if (attempt == 1) 2_000 else 4_000)
                try {
                    val balance = state.refreshBalanceOnly()
                    latestTotal = balance.total
                    if (before != null &&
                        balance.total >= before + paid - 0.01
                    ) {
                        arrived = true
                        break
                    }
                } catch (e: CancellationException) {
                    verifying = false
                    throw e
                } catch (e: Exception) {
                    // 查询失败继续下一轮；都失败按暂未查到到账提示。
                }
            }
            verifying = false
            if (arrived) {
                resultTitle = "充值已到账"
                resultMessage = latestTotal?.let {
                    "校园卡当前余额 ${formatMoney(it)}。"
                } ?: "校园卡余额已更新，下拉刷新可核对。"
            } else {
                resultTitle = "暂未查到到账"
                resultMessage = "如果已经付款成功，到账可能稍有延迟，" +
                    "请稍后下拉刷新核对余额；未确认到账前请勿重复充值。"
            }
        }
    }

    // 从支付宝等外部 App 回来：自动核对一次，到账直接关收银台提示；
    // 未到账不关页，用户可继续在收银台操作或手动完成核对。
    fun autoCheckAfterExternalReturn() {
        if (!externalAppOpened || checkout == null || autoChecking) return
        val before = balanceBefore ?: return
        val paid = checkoutAmount
        autoChecking = true
        scope.launch {
            try {
                val balance = state.refreshBalanceOnly()
                if (balance.total >= before + paid - 0.01) {
                    checkout = null
                    externalAppOpened = false
                    resultTitle = "充值已到账"
                    resultMessage = "校园卡当前余额 ${formatMoney(balance.total)}。"
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 自动核对失败不打扰，手动「完成」还会再核对。
            } finally {
                autoChecking = false
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = {
            // 下单/核对/收银台打开期间不让下滑关掉，免得流程被腰斩。
            if (!creating && !verifying && checkout == null) onDismiss()
        },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = t.background,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "校园卡充值", color = t.textPrimary, fontSize = 22.sp,
                    fontWeight = FontWeight.Bold,
                )
                Spacer(Modifier.weight(1f))
                Icon(
                    Icons.Filled.Close, contentDescription = "关闭",
                    tint = t.textSecondary,
                    modifier = Modifier
                        .size(26.dp)
                        .clickable(enabled = !creating && !verifying) { onDismiss() },
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                state.balance?.let { "当前余额 ${formatMoney(it.total)}" }
                    ?: "当前余额加载中…",
                color = t.textSecondary, fontSize = 14.sp,
            )

            Spacer(Modifier.height(18.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("充值渠道", color = t.textSecondary, fontSize = 14.sp)
                Spacer(Modifier.weight(1f))
                when {
                    loadingGateway -> Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(
                            color = t.primary, modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("正在获取…", color = t.textSecondary, fontSize = 14.sp)
                    }
                    gateway != null -> Text(
                        // 渠道名接口原样显示，不改名。
                        gateway!!.gatewayName, color = t.textPrimary, fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    else -> Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            gatewayError ?: "渠道获取失败",
                            color = t.brickRed, fontSize = 14.sp,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "重试", color = t.primary, fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier
                                .clickable { loadGateway() }
                                .padding(4.dp),
                        )
                    }
                }
            }

            Spacer(Modifier.height(18.dp))
            Text("选择金额", color = t.textSecondary, fontSize = 14.sp)
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                RECHARGE_PRESETS.forEachIndexed { index, preset ->
                    val selected = !useCustom && index == selectedPreset
                    Box(
                        Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(14.dp))
                            .background(if (selected) t.primary else t.card)
                            .border(
                                1.dp,
                                if (selected) t.primary else t.hairline,
                                RoundedCornerShape(14.dp),
                            )
                            .clickable {
                                selectedPreset = index
                                customText = ""
                                useCustom = false
                            }
                            .padding(vertical = 14.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            "¥$preset",
                            color = if (selected) t.onPrimary else t.textPrimary,
                            fontSize = 16.sp, fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            // 普通键盘（可自由切换输入法，不强制九宫格），只过滤数字与小数点。
            YigeTextField(
                value = customText,
                onValueChange = { input ->
                    customText = filterAmountInput(input)
                    useCustom = customText.isNotEmpty()
                },
                placeholder = "自定义金额（元）",
                keyboardType = KeyboardType.Text,
            )
            if (useCustom && amount != null && !amountIsValid) {
                Spacer(Modifier.height(6.dp))
                Text(
                    if (amount <= 0) "充值金额要大于 0 元"
                    else "单次充值金额不能超过 10000 元",
                    color = t.brickRed, fontSize = 13.sp,
                )
            }

            Spacer(Modifier.height(20.dp))
            if (verifying) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    CircularProgressIndicator(
                        color = t.primary, modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                    )
                    Spacer(Modifier.width(10.dp))
                    Text("正在核对到账…", color = t.textSecondary, fontSize = 15.sp)
                }
            } else {
                PrimaryButton(
                    text = when {
                        creating -> "正在下单…"
                        amount != null && amountIsValid ->
                            "确认充值 ${formatMoney(amount)}"
                        else -> "确认充值"
                    },
                    enabled = gateway != null && amountIsValid && !creating,
                ) {
                    showConfirm = true
                }
            }
            Spacer(Modifier.height(10.dp))
            Text(
                "付款在所选渠道的收银台完成，充值到账以校园卡余额为准；" +
                    "付款后返回本页会自动核对余额。",
                color = t.textTertiary, fontSize = 12.sp,
            )
        }
    }

    if (showConfirm && gateway != null && amount != null && amountText != null) {
        ConfirmAlert(
            title = "确认充值？",
            message = "充值金额 ${formatMoney(amount)}，渠道：${gateway!!.gatewayName}。" +
                "确认后将创建订单并打开付款页面。",
            confirmText = "确认下单",
            onConfirm = {
                showConfirm = false
                creating = true
                checkoutAmount = amount
                val gw = gateway!!
                val text = amountText
                scope.launch {
                    try {
                        // 先拿到当前余额作到账核对基线；查不到就不下单，
                        // 避免付款后无从判断是否到账（此时订单尚未创建）。
                        balanceBefore = try {
                            state.refreshBalanceOnly().total
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            alertMessage =
                                "暂时查不到当前校园卡余额，请稍后重试再充值"
                            return@launch
                        }
                        externalAppOpened = false
                        checkout = state.createRechargeOrder(gw, text)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        alertMessage = e.userFacingMessage()
                    } finally {
                        creating = false
                    }
                }
            },
            onDismiss = { showConfirm = false },
        )
    }

    checkout?.let { current ->
        RechargeCheckoutDialog(
            checkout = current,
            gatewayName = gateway?.gatewayName ?: "校园卡充值",
            onExternalLaunched = { externalAppOpened = true },
            onExternalReturned = { autoCheckAfterExternalReturn() },
            onFinish = { finishCheckoutAndVerify() },
        )
    }

    alertMessage?.let { message ->
        InfoAlert(title = "提示", message = message, onDismiss = { alertMessage = null })
    }
    resultMessage?.let { message ->
        InfoAlert(
            title = resultTitle ?: "提示",
            message = message,
            onDismiss = {
                resultTitle = null
                resultMessage = null
                onDismiss()
            },
        )
    }
}

/** 自定义金额过滤：只留数字与一个小数点，整数最多 5 位、小数最多 2 位。 */
private fun filterAmountInput(input: String): String {
    val filtered = input.filter { it in '0'..'9' || it == '.' }
    val dotIndex = filtered.indexOf('.')
    if (dotIndex < 0) return filtered.take(5)
    val intPart = filtered.substring(0, dotIndex).take(5)
    val fracPart = filtered.substring(dotIndex + 1)
        .filter { it in '0'..'9' }.take(2)
    return "${intPart.ifEmpty { "0" }}.$fracPart"
}

/** 收银台全屏页：WebView 打开链接/表单，外部 scheme 交系统打开。 */
@Composable
private fun RechargeCheckoutDialog(
    checkout: RechargeCheckout,
    gatewayName: String,
    onExternalLaunched: () -> Unit,
    onExternalReturned: () -> Unit,
    onFinish: () -> Unit,
) {
    val t = LocalTokens.current
    val context = LocalContext.current
    var progress by remember { mutableIntStateOf(0) }
    var pageError by remember { mutableStateOf<String?>(null) }
    var externalLaunched by remember { mutableStateOf(false) }
    var externalReturned by remember { mutableStateOf(false) }
    val webViewHolder = remember { mutableStateOf<WebView?>(null) }

    // 直接是外部 scheme（alipays:// 等）时不进 WebView，交系统打开；
    // 表单 action 是外部 scheme 同理（postUrl/loadUrl 不走
    // shouldOverrideUrlLoading，塞进 WebView 只会报未知 scheme）。
    val externalUrl = when (checkout) {
        is RechargeCheckout.Url -> checkout.url
        is RechargeCheckout.Form -> checkout.action
        is RechargeCheckout.Html -> null
    }?.takeIf { !isHttpUrl(it) }

    LaunchedEffect(checkout) {
        if (externalUrl != null) {
            externalLaunched = true
            onExternalLaunched()
            if (!openExternalUrl(context, externalUrl, webViewHolder.value)) {
                pageError = "未找到可打开支付的应用，请确认已安装后重试"
            }
        }
    }

    // 从支付应用返回本 App 时给出核对提示（不自动关页，免得打断收银台回跳）。
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && externalLaunched) {
                externalReturned = true
                onExternalReturned()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    BackHandler {
        val webView = webViewHolder.value
        if (webView != null && webView.canGoBack()) webView.goBack()
        else onFinish()
    }

    Dialog(
        onDismissRequest = onFinish,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .background(t.background)
                .statusBarsPadding()
                .navigationBarsPadding(),
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    Icons.Filled.Close, contentDescription = "关闭",
                    tint = t.textSecondary,
                    modifier = Modifier
                        .size(26.dp)
                        .clickable { onFinish() },
                )
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        "校园卡充值", color = t.textPrimary, fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(gatewayName, color = t.textTertiary, fontSize = 12.sp)
                }
                TextButton(onClick = onFinish) {
                    Text(
                        "完成", color = t.primary, fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
            if (progress in 1..99 && externalUrl == null) {
                LinearProgressIndicator(
                    progress = { progress / 100f },
                    color = t.primary,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            pageError?.let { error ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .background(t.brickRed.copy(alpha = 0.12f))
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(error, color = t.brickRed, fontSize = 14.sp, modifier = Modifier.weight(1f))
                    if (externalUrl == null) {
                        Text(
                            "重试", color = t.primary, fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier
                                .clickable {
                                    pageError = null
                                    webViewHolder.value?.reload()
                                }
                                .padding(4.dp),
                        )
                    }
                }
            }
            if (externalReturned && pageError == null) {
                Text(
                    "已从支付应用返回，付款完成后点右上角「完成」核对到账。",
                    color = t.textSecondary, fontSize = 13.sp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(t.primary.copy(alpha = 0.10f))
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                )
            }

            if (externalUrl != null) {
                Column(
                    Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        if (pageError == null) {
                            "已打开支付应用，请在支付应用内完成付款。"
                        } else {
                            "无法打开支付应用。"
                        },
                        color = t.textPrimary, fontSize = 16.sp,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "付款完成后返回这里，点「完成」核对到账。",
                        color = t.textSecondary, fontSize = 14.sp,
                    )
                    Spacer(Modifier.height(20.dp))
                    if (pageError != null) {
                        PrimaryButton("重新打开支付应用", onClick = {
                            val targetUrl = externalUrl
                            if (targetUrl != null) {
                                pageError = null
                                externalLaunched = true
                                onExternalLaunched()
                                if (!openExternalUrl(
                                        context, targetUrl, webViewHolder.value,
                                    )
                                ) {
                                    pageError =
                                        "未找到可打开支付的应用，请确认已安装后重试"
                                }
                            }
                        })
                        Spacer(Modifier.height(12.dp))
                    }
                    PrimaryButton("完成，核对到账", onClick = onFinish)
                }
            } else {
                key(checkout) {
                    AndroidView(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        factory = { ctx ->
                            WebView(ctx).apply {
                                webViewHolder.value = this
                                settings.userAgentString =
                                    "Mozilla/5.0 (Linux; Android 12; SM-S9280 " +
                                        "Build/V417IR; wv) AppleWebKit/537.36 " +
                                        "(KHTML, like Gecko) Version/4.0 " +
                                        "Chrome/110.0.5481.154 Mobile Safari/537.36 " +
                                        "Wanxiao/5.8.9 Wmxy/5.8.37"
                                settings.javaScriptEnabled = true
                                // 收银台 window.open 拉起支付页时走
                                // onCreateWindow 在当前页打开，不丢页面。
                                settings.setSupportMultipleWindows(true)
                                settings.javaScriptCanOpenWindowsAutomatically = true
                                settings.domStorageEnabled = true
                                settings.loadWithOverviewMode = true
                                settings.useWideViewPort = true
                                settings.builtInZoomControls = false
                                settings.displayZoomControls = false
                                CookieManager.getInstance()
                                    .setAcceptThirdPartyCookies(this, true)
                                webViewClient = object : WebViewClient() {
                                    override fun shouldOverrideUrlLoading(
                                        view: WebView,
                                        request: WebResourceRequest,
                                    ): Boolean {
                                        val url = request.url.toString()
                                        if (isHttpUrl(url)) return false
                                        if (isReturnScheme(url)) {
                                            // 完美校园回跳：付款结束，关页核对到账。
                                            AppLog.log(
                                                "充值", "收银台回跳",
                                                "付款流程结束，核对到账",
                                            )
                                            onFinish()
                                            return true
                                        }
                                        // alipays://、weixin://、intent:// 等交系统打开。
                                        externalLaunched = true
                                        externalReturned = false
                                        onExternalLaunched()
                                        if (!openExternalUrl(ctx, url, view)) {
                                            AppLog.log(
                                                "充值", "拉起支付应用",
                                                "失败：未找到可打开支付的应用",
                                            )
                                            pageError =
                                                "未找到可打开支付的应用，请确认已安装后重试"
                                        }
                                        return true
                                    }

                                    override fun onReceivedError(
                                        view: WebView,
                                        request: WebResourceRequest,
                                        error: WebResourceError,
                                    ) {
                                        if (request.isForMainFrame) {
                                            // 只记错误码，不记收银台链接。
                                            AppLog.log(
                                                "充值", "收银台页面加载",
                                                "失败：错误码=${error.errorCode}",
                                            )
                                            pageError = "支付页面加载失败，请检查网络后重试"
                                        }
                                    }
                                }
                                webChromeClient = object : WebChromeClient() {
                                    override fun onProgressChanged(
                                        view: WebView,
                                        newProgress: Int,
                                    ) {
                                        progress = newProgress
                                    }

                                    override fun onJsAlert(
                                        view: WebView,
                                        url: String,
                                        message: String,
                                        result: android.webkit.JsResult,
                                    ): Boolean {
                                        android.app.AlertDialog.Builder(ctx)
                                            .setMessage(message)
                                            .setPositiveButton("好") { _, _ ->
                                                result.confirm()
                                            }
                                            .setOnCancelListener { result.cancel() }
                                            .show()
                                        return true
                                    }

                                    override fun onJsConfirm(
                                        view: WebView,
                                        url: String,
                                        message: String,
                                        result: android.webkit.JsResult,
                                    ): Boolean {
                                        android.app.AlertDialog.Builder(ctx)
                                            .setMessage(message)
                                            .setPositiveButton("确定") { _, _ ->
                                                result.confirm()
                                            }
                                            .setNegativeButton("取消") { _, _ ->
                                                result.cancel()
                                            }
                                            .setOnCancelListener { result.cancel() }
                                            .show()
                                        return true
                                    }

                                    // 收银台 window.open 时在当前页打开，不丢页面。
                                    override fun onCreateWindow(
                                        view: WebView,
                                        isDialog: Boolean,
                                        isUserGesture: Boolean,
                                        resultMsg: Message,
                                    ): Boolean {
                                        val transport =
                                            resultMsg.obj as WebView.WebViewTransport
                                        transport.webView = view
                                        resultMsg.sendToTarget()
                                        return true
                                    }
                                }
                                loadCheckout(checkout)
                            }
                        },
                        onRelease = { webView ->
                            if (webViewHolder.value === webView) {
                                webViewHolder.value = null
                            }
                            webView.stopLoading()
                            webView.destroy()
                        },
                    )
                }
            }
        }
    }
}

private fun isHttpUrl(url: String): Boolean {
    val lower = url.lowercase()
    return lower.startsWith("https://") || lower.startsWith("http://")
}

/** 完美校园自有回跳 scheme：付款结束回跳，关收银台核对到账。 */
private fun isReturnScheme(url: String): Boolean {
    val scheme = url.substringBefore("://", "").lowercase()
    return scheme in setOf("wanxiao", "wmxy", "newcapec", "ncp")
}

/** 把收银台入口加载进 WebView：链接直开、表单 POST/GET、HTML 整段加载。 */
private fun WebView.loadCheckout(checkout: RechargeCheckout) {
    when (checkout) {
        is RechargeCheckout.Url -> loadUrl(checkout.url)
        is RechargeCheckout.Form -> {
            val encoded = checkout.fields.joinToString("&") { (name, value) ->
                "${URLEncoder.encode(name, "UTF-8")}=${URLEncoder.encode(value, "UTF-8")}"
            }
            if (checkout.method == "GET") {
                val separator = if (checkout.action.contains('?')) "&" else "?"
                loadUrl(checkout.action + separator + encoded)
            } else {
                postUrl(checkout.action, encoded.toByteArray(Charsets.UTF_8))
            }
        }
        is RechargeCheckout.Html -> {
            var html = checkout.html
            // 裸表单片段补上完整页面与自动提交，免得停在空白表单页。
            if (!html.contains("<html", ignoreCase = true)) {
                html = "<!DOCTYPE html><html><head><meta charset=\"utf-8\">" +
                    "<meta name=\"viewport\" content=\"width=device-width, " +
                    "initial-scale=1\"></head><body>" +
                    "<p style=\"font-family:sans-serif;color:#666;" +
                    "text-align:center;margin-top:40px\">正在打开付款页面…</p>" +
                    html +
                    "<script>var f=document.forms[0];if(f){f.submit();}</script>" +
                    "</body></html>"
            } else if (!html.contains("submit", ignoreCase = true)) {
                html += "<script>window.onload=function(){" +
                    "if(document.forms.length>0)document.forms[0].submit();};</script>"
            }
            loadDataWithBaseURL(
                "https://app.17wanxiao.com/", html, "text/html", "UTF-8", null,
            )
        }
    }
}

/**
 * 外部 scheme 交系统打开（alipays:// 等）。intent:// 按系统规则解析，
 * 打不开时用 browser_fallback_url 回落到 WebView。成功返回 true。
 */
private fun openExternalUrl(context: Context, url: String, webView: WebView?): Boolean {
    return try {
        val intent = if (url.startsWith("intent://", ignoreCase = true)) {
            Intent.parseUri(url, Intent.URI_INTENT_SCHEME).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
                component = null
                selector = null
            }
        } else {
            Intent(Intent.ACTION_VIEW, Uri.parse(url))
        }
        context.startActivity(intent)
        true
    } catch (e: ActivityNotFoundException) {
        val fallback = try {
            Intent.parseUri(url, Intent.URI_INTENT_SCHEME)
                .getStringExtra("browser_fallback_url")
        } catch (ignored: Exception) {
            null
        }
        if (!fallback.isNullOrEmpty() && webView != null && isHttpUrl(fallback)) {
            webView.loadUrl(fallback)
            true
        } else {
            false
        }
    } catch (e: Exception) {
        false
    }
}
