package com.cxy.genesis.connector;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static com.cxy.genesis.connector.Json.*;

/**
 * 工作站的本地配置，对应 YAML 的 connector 节点。Spring 会把 site-id 这样的键绑定到 siteId。
 * id 标识连接器，siteId 标识现场，stationId 标识工作站。libraryIds 列出允许访问的工程库。
 */
@ConfigurationProperties("connector")
record Station(String id, String siteId, String stationId, List<String> libraryIds, URI apiBase,
               Path workDir, Duration pollInterval, Genesis genesis, boolean lanDemo) {
    enum Mode { SCRIPT, GATEWAY }

    /**
     * entryRef 是向平台登记的入口标识。实际启动的程序和固定参数由本机 command 指定。
     * GATEWAY 用 session 选择已登录的会话。timeout 限制单次进程运行时间，一次取图可能调用多次。
     */
    record Genesis(Mode mode, String entryRef, List<String> command, String session, Duration timeout,
                   String panelDatabase) {
        @org.springframework.boot.context.properties.bind.ConstructorBinding
        Genesis {}

        Genesis(Mode mode, String entryRef, List<String> command, String session, Duration timeout) {
            this(mode, entryRef, command, session, timeout, null);
        }

        // 物理库名只能由工作站本地指定。未配置的原有安装继续只读取。
        boolean panelEnabled() {
            return mode == Mode.GATEWAY && panelDatabase != null && panelDatabase.matches("[a-z0-9_]{1,31}");
        }
    }

    /** 所有模式都检查本地运行条件。只有需要联系平台的模式才检查设备标识、入口和平台地址。 */
    void validate(boolean online) {
        check(genesis != null && genesis.mode != null && genesis.command != null && !genesis.command.isEmpty()
                && Path.of(genesis.command.getFirst()).isAbsolute(), "CONFIGURE_GENESIS_COMMAND");
        check(genesis.timeout != null && genesis.timeout.toSeconds() > 0 && pollInterval != null && pollInterval.toSeconds() >= 1,
                "INVALID_INTERVAL");
        check(libraryIds != null && !libraryIds.isEmpty(), "CONFIGURE_LIBRARY");
        libraryIds.forEach(Json::id);
        if (genesis.mode == Mode.GATEWAY) {
            // Gateway 的查询按 Job 名定位工程，没有独立的选库参数。现场需确认会话与库的对应关系。
            check(libraryIds.size() == 1, "GATEWAY_ONE_LIBRARY_ONLY");
        }
        if (online) {
            Json.id(id);
            Json.id(siteId);
            Json.id(stationId);
            Json.id(genesis.entryRef);
            // 演示服务走单独的 HTTP 路径且不带设备凭据。地址范围和路径必须同时匹配，正式模式仍要求 HTTPS。
            if (lanDemo) {
                check(apiBase != null && apiBase.getHost() != null
                        && apiBase.toString().matches("http://(?:192\\.168\\.\\d{1,3}\\.\\d{1,3}|127\\.0\\.0\\.1):\\d{1,5}/api/ai/genesis-demo/v1/?")
                        && apiBase.getPort() > 0 && apiBase.getPort() <= 65535, "CONFIGURE_LAN_DEMO_API_BASE");
                return;
            }
            check(apiBase != null && "https".equalsIgnoreCase(apiBase.getScheme()) && apiBase.getHost() != null
                    && apiBase.getUserInfo() == null && apiBase.getQuery() == null && apiBase.getFragment() == null
                    && !apiBase.getHost().endsWith(".example.com"), "CONFIGURE_HTTPS_API_BASE");
        }
    }

    /** 激活、心跳和领任务共用的身份字段。修改这些值也会影响已激活设备读取本地凭据。 */
    ObjectNode identity() {
        return object().put("connectorId", id).put("siteId", siteId).put("stationId", stationId);
    }

    /** 相对 work-dir 按进程启动目录解析。IDE 和命令行的工作目录不同，看到的任务记录也可能不同。 */
    Path root() {
        return workDir.toAbsolutePath().normalize();
    }

    Path panelLock() { return root().resolve("panel-write.lock"); }
}
