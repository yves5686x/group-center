package com.khm.group.center.service.agent

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.khm.group.center.datatype.agent.AgentDiskUsageResponse
import com.khm.group.center.datatype.agent.AgentGpuCount
import com.khm.group.center.datatype.agent.AgentGpuTaskInfoResponse
import com.khm.group.center.datatype.agent.AgentGpuUsageInfo
import com.khm.group.center.datatype.agent.AgentSystemInfo
import com.khm.group.center.utils.program.Slf4jKt
import com.khm.group.center.utils.program.Slf4jKt.Companion.logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.util.concurrent.TimeUnit

/**
 * nvi-notify(agent)REST 接口客户端。
 *
 * 后端主动 pull agent 数据（前端原先直连 agent 的链路改为经服务器中转）。
 * 所有方法在网络/解析失败时返回 null，由上层做 last-known-good 回退。
 */
@Component
@Slf4jKt
class NviNotifyAgentClient {

    private val client = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .callTimeout(8, TimeUnit.SECONDS)
        .build()

    private val objectMapper = jacksonObjectMapper()
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

    /**
     * agent 基地址前缀。
     * 生产配置中机器的 apiUrl 是相对路径（如 /gpu/3090），
     * 由公网入口（反向代理）转发到内网 agent；后端 pull 时需拼接该 origin。
     * 若 apiUrl 本身已是 http(s) 绝对地址，则忽略此前缀。
     */
    // 权威来源：application.yml 的 realtime.agent-base-url（默认空串，由 yml 的
    // ${REALTIME_AGENT_BASE_URL:} 占位符承接环境变量）
    @Value("\${realtime.agent-base-url}")
    private var agentBaseUrl: String = ""

    suspend fun getGpuCount(baseUrl: String): AgentGpuCount? =
        getJson(joinUrl(baseUrl, "gpu_count"), AgentGpuCount::class.java)

    suspend fun getGpuUsageInfo(baseUrl: String, gpuIndex: Int): AgentGpuUsageInfo? =
        getJson(
            joinUrl(baseUrl, "gpu_usage_info") + "?gpuIndex=$gpuIndex",
            AgentGpuUsageInfo::class.java
        )

    suspend fun getGpuTaskInfo(baseUrl: String, gpuIndex: Int): AgentGpuTaskInfoResponse? =
        getJson(
            joinUrl(baseUrl, "gpu_task_info") + "?gpuIndex=$gpuIndex",
            AgentGpuTaskInfoResponse::class.java
        )

    suspend fun getSystemInfo(baseUrl: String): AgentSystemInfo? =
        getJson(joinUrl(baseUrl, "system_info"), AgentSystemInfo::class.java)

    suspend fun getDiskUsage(baseUrl: String): AgentDiskUsageResponse? =
        getJson(joinUrl(baseUrl, "disk_usage"), AgentDiskUsageResponse::class.java)

    /**
     * 拼接 baseUrl 与路径，保留 scheme（不把 http:// 压成 http:/）。
     * 若 baseUrl 为相对路径，则用 [agentBaseUrl] 补全为绝对地址。
     */
    private fun joinUrl(baseUrl: String, path: String): String {
        var base = baseUrl.trim()
        if (!base.startsWith("http://") && !base.startsWith("https://")) {
            // agentBaseUrl 未配置时会拼出 "/gpu/3090/gpu_count" 这种无 scheme 的地址，
            // OkHttp 会抛 IllegalArgumentException 并在 getJson 里被吞成 null，
            // 表现为「agent 不可达」——实际只是少一个环境变量，排查方向会被带偏。
            // 这里直接抛出，让错误信息指向真正的根因。
            check(agentBaseUrl.isNotBlank()) {
                "REALTIME_AGENT_BASE_URL 未配置，但机器 ${baseUrl.trim()} 使用的是相对 apiUrl；" +
                    "请设置该环境变量，或把 apiUrl 改成完整的 http(s) 绝对地址"
            }
            base = agentBaseUrl.trim().trimEnd('/') + "/" + base.trimStart('/')
        }
        base = base.trimEnd('/')
        val p = path.trim().trimStart('/')
        return "$base/$p"
    }

    private suspend fun <T> getJson(url: String, clazz: Class<T>): T? {
        return try {
            val request = Request.Builder().url(url).get().build()
            withContext(Dispatchers.IO) {
                suspendCancellableCoroutine { continuation ->
                    val call = client.newCall(request)
                    // 超时会关闭正在读的连接。同步执行留在子协程中，直到响应关闭才退出。
                    continuation.invokeOnCancellation { call.cancel() }
                    if (continuation.isActive) {
                        val result = try {
                            Result.success(readJson(call, url, clazz))
                        } catch (e: Exception) {
                            Result.failure(e)
                        }
                        continuation.resumeWith(result)
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Agent request error: $url - ${e.message}")
            null
        }
    }

    private fun <T> readJson(call: Call, url: String, clazz: Class<T>): T? = call.execute().use { response ->
        if (!response.isSuccessful) {
            logger.warn("Agent request failed: $url -> HTTP ${response.code}")
            return@use null
        }
        val body = response.body.string()
        if (body.isBlank()) {
            logger.warn("Agent request empty body: $url")
            return@use null
        }
        objectMapper.readValue(body, clazz)
    }
}
