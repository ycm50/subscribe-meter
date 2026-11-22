package com.ycm50.subscribemeter.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.ycm50.subscribemeter.appGraph
import com.ycm50.subscribemeter.core.ProviderSnapshot
import com.ycm50.subscribemeter.data.AppConfig
import com.ycm50.subscribemeter.data.ProviderConfig
import com.ycm50.subscribemeter.data.ProviderType
import com.ycm50.subscribemeter.providers.OpenDesignDeviceAuth
import com.ycm50.subscribemeter.providers.OpenDesignProvider
import com.ycm50.subscribemeter.repo.RefreshOutcome
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** 授权登录状态。 */
enum class LoginStatus { IDLE, STARTING, WAITING, SUCCEEDED, FAILED }

data class LoginState(
    val status: LoginStatus = LoginStatus.IDLE,
    val userCode: String = "",
    val activationUrl: String = "",
    val message: String = "",
)

/** 主界面状态。 */
data class UiState(
    val config: AppConfig = AppConfig(),
    val snapshots: Map<String, ProviderSnapshot> = emptyMap(),
    val refreshing: Boolean = false,
    val lastRefreshAt: Long = 0L,
    val message: String = "",
)

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val graph = application.appGraph

    private val _state = MutableStateFlow(UiState(config = graph.config.config()))
    val state: StateFlow<UiState> = _state.asStateFlow()

    /** OpenDesign 浏览器授权登录的界面状态。 */
    private val _login = MutableStateFlow(LoginState())
    val login: StateFlow<LoginState> = _login.asStateFlow()

    private var loginJob: Job? = null
    private var loginDevice: OpenDesignDeviceAuth.DeviceAuthorization? = null

    init {
        // 冷启动:先展示上次快照,再进行首次刷新。
        graph.repository.restoreFromDisk()
        viewModelScope.launch {
            graph.repository.snapshots.collect { snapshots ->
                _state.value = _state.value.copy(snapshots = snapshots)
            }
        }
        viewModelScope.launch {
            graph.repository.refreshing.collect { refreshing ->
                _state.value = _state.value.copy(refreshing = refreshing)
            }
        }
        viewModelScope.launch {
            graph.repository.lastRefreshAt.collect { at ->
                _state.value = _state.value.copy(lastRefreshAt = at)
            }
        }
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            val outcome: RefreshOutcome = graph.repository.refreshAll()
            _state.value = _state.value.copy(message = summary(outcome))
            maybeNotify(outcome)
        }
    }

    private fun summary(outcome: RefreshOutcome): String {
        val total = outcome.snapshots.size
        val failed = outcome.snapshots.values.count { it.error.isNotEmpty() }
        return if (failed == 0) "已刷新 " + total + " 个额度源" else "已刷新 " + total + " 个额度源," + failed + " 个失败"
    }

    private fun maybeNotify(outcome: RefreshOutcome) {
        val config = graph.config.config()
        if (!config.notifyEnabled) return
        val tightest = outcome.tightest ?: return
        val percent = tightest.second.percent ?: return
        if (percent < config.notifyThreshold) return
        val provider = config.providers.firstOrNull { it.id == tightest.first.providerId } ?: return
        NotificationHelper.notifyTight(getApplication<Application>(), provider.name, tightest.second.label, percent)
    }

    // ── 配置编辑 ────────────────────────────────────────────────────────────

    fun saveProvider(provider: ProviderConfig, keyValue: String?) {
        graph.config.upsert(provider)
        if (keyValue != null) graph.config.setSecret(provider.id, keyValue)
        _state.value = _state.value.copy(config = graph.config.config())
        refresh()
    }

    fun deleteProvider(providerId: String) {
        graph.config.remove(providerId)
        graph.repository.forget(providerId)
        _state.value = _state.value.copy(config = graph.config.config())
    }

    fun setRefreshMinutes(minutes: Int) {
        val config = graph.config.config()
        graph.config.save(config.copy(refreshMinutes = minutes.coerceIn(1, 1440)))
        _state.value = _state.value.copy(config = graph.config.config())
    }

    fun setNotify(enabled: Boolean, threshold: Int) {
        val config = graph.config.config()
        graph.config.save(config.copy(notifyEnabled = enabled, notifyThreshold = threshold.coerceIn(1, 100)))
        _state.value = _state.value.copy(config = graph.config.config())
    }

    fun setProxy(url: String) {
        val config = graph.config.config()
        graph.config.save(config.copy(proxyUrl = url.trim()))
        _state.value = _state.value.copy(config = graph.config.config())
    }

    fun exportConfig(): String = graph.config.exportJson()

    fun importConfig(text: String): String = runCatching {
        val count = graph.config.importJson(text)
        _state.value = _state.value.copy(config = graph.config.config())
        refresh()
        "已导入 " + count + " 个额度源"
    }.getOrElse { "导入失败:" + (it.message ?: "格式不正确") }

    fun secretOf(providerId: String): String = graph.config.secret(providerId)

    fun hasSecret(providerId: String): Boolean = graph.config.secret(providerId).isNotEmpty()

    fun clearMessage() {
        _state.value = _state.value.copy(message = "")
    }

    // ── OpenDesign 浏览器授权登录 ─────────────────────────────────────────

    /**
     * 发起 Vela 设备授权:拿到验证码与激活链接后开轮询,授权在浏览器完成。
     *
     * 三个条件全满足才算「已登录」,缺一个都会按失败处理:
     *  (1) 服务端真的返回了 controlKey(不是 JSON null);
     *  (2) 用该 key 打 workspaces/current 成功(说明 key 当场可用);
     *  (3) 调通官方登录的收尾步骤 /complete(把设备授权从 approved 收尾为 completed)。
     * (3) 是长期有效的关键:不做的话授权停在 approved,会话过期后 controlKey 一起失效。
     */
    fun startOpenDesignLogin(providerId: String) {
        loginJob?.cancel()
        loginJob = viewModelScope.launch {
            _login.value = LoginState(status = LoginStatus.STARTING)
            val device = runCatching { OpenDesignDeviceAuth.create(graph.network, deviceHostLabel()) }
                .getOrElse { error ->
                    _login.value = LoginState(status = LoginStatus.FAILED, message = "申请授权码失败:" + (error.message ?: "未知错误"))
                    return@launch
                }
            loginDevice = device
            _login.value = LoginState(
                status = LoginStatus.WAITING,
                userCode = device.userCode,
                activationUrl = device.activationUrl,
                message = "在浏览器里确认验证码 " + device.userCode,
            )
            val deadline = System.currentTimeMillis() + 10 * 60 * 1000
            while (System.currentTimeMillis() < deadline) {
                delay(device.pollIntervalSeconds * 1000L)
                when (val polled = OpenDesignDeviceAuth.poll(graph.network, device.deviceId, device.deviceSecret)) {
                    OpenDesignDeviceAuth.PollResult.Pending -> Unit
                    is OpenDesignDeviceAuth.PollResult.Approved -> {
                        // 拿到 key 不等于可用:先打一次 workspaces/current 验证。
                        val verified = OpenDesignProvider.verify(graph.network, polled.controlKey)
                        if (verified == null) {
                            _login.value = LoginState(
                                status = LoginStatus.FAILED,
                                userCode = device.userCode,
                                activationUrl = device.activationUrl,
                                message = "授权已返回,但登录态校验未通过(未取到工作区),请重试",
                            )
                            return@launch
                        }
                        // 官方登录的最后一步:向服务端确认「凭据已落地」(/complete)。
                        // 漏掉它,设备授权停在 approved,会话 expiresAt(约 10 分钟)一过
                        // controlKey 就被一起作废 —— 之前「登录态活不久」的根因。
                        if (!OpenDesignDeviceAuth.complete(graph.network, device.deviceId, device.deviceSecret)) {
                            _login.value = LoginState(
                                status = LoginStatus.FAILED,
                                userCode = device.userCode,
                                activationUrl = device.activationUrl,
                                message = "登录确认失败(/complete 未通过),请重试",
                            )
                            return@launch
                        }
                        // 这次设备授权已经走完,清掉本地句柄:之后不会再有 /cancel 打到它身上。
                        loginDevice = null
                        // 两步都过了才落地:controlKey 进保险箱,controlKeyId(吊销身份)进配置。
                        graph.config.setSecret(providerId, polled.controlKey)
                        // 注意:新建额度源时用户往往先点登录再点保存,这时配置里还没有这条 ——
                        // 需要自己补一条同 id 的记录,否则 workspaceId / controlKeyId 会静默丢掉
                        // (用户之后点保存会用同一个 id upsert 覆盖成他填的字段)。
                        val existing = graph.config.config().providers.firstOrNull { it.id == providerId }
                            ?: ProviderConfig(id = providerId, type = ProviderType.OPENDESIGN.id, name = "OpenDesign Cloud")
                        val next = existing.copy(
                            workspaceId = if (existing.workspaceId.isBlank()) verified.first else existing.workspaceId,
                            openDesignControlKeyId = polled.controlKeyId,
                        )
                        if (next != existing) graph.config.upsert(next)
                        _state.value = _state.value.copy(config = graph.config.config())
                        _login.value = LoginState(
                            status = LoginStatus.SUCCEEDED,
                            userCode = device.userCode,
                            activationUrl = device.activationUrl,
                            message = (if (polled.email.isEmpty()) "登录成功" else "登录成功:" + polled.email) +
                                "(工作区 " + verified.first + ")",
                        )
                        _state.value = _state.value.copy(message = "OpenDesign 登录成功")
                        refresh()
                        return@launch
                    }
                    is OpenDesignDeviceAuth.PollResult.Failed -> {
                        _login.value = LoginState(status = LoginStatus.FAILED, message = polled.message)
                        return@launch
                    }
                }
            }
            _login.value = LoginState(status = LoginStatus.FAILED, message = "授权超时,请重新发起登录")
        }
    }

    /** 设备授权里上报的 host:和官方 CLI 一样用真实设备名,不再固定成 "android"。 */
    private fun deviceHostLabel(): String {
        val model = android.os.Build.MODEL.orEmpty().trim()
        return if (model.isEmpty()) "android" else "android-" + model.replace(' ', '-')
    }

    /** 取消登录(同时通知服务端取消,避免留下悬挂设备)。 */
    fun cancelOpenDesignLogin() {
        val device = loginDevice
        loginJob?.cancel()
        loginJob = null
        loginDevice = null
        _login.value = LoginState()
        if (device != null) {
            viewModelScope.launch { OpenDesignDeviceAuth.cancel(graph.network, device.deviceId, device.deviceSecret) }
        }
    }

}