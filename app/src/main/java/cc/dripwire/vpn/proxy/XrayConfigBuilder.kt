package cc.dripwire.vpn.proxy

import org.json.JSONArray
import org.json.JSONObject

/**
 * Builds a complete Xray-core config.json from one [ProxyOutbound]: a plain, unauthenticated
 * SOCKS5 inbound on 127.0.0.1:[socksPort] feeding straight into that outbound. hev-socks5-tunnel
 * (the TUN-to-SOCKS5 relay, unchanged from the hysteria-only version of this app) talks to that
 * inbound; Xray does the actual vmess/vless/trojan/shadowsocks/socks protocol work from there to
 * the real server.
 *
 * Field names follow the standard V2Ray/Xray-core config schema — see
 * https://guide.v2fly.org (vmess/vless) and https://xtls.github.io (trojan/shadowsocks), which
 * this project's ConfigTranslator was checked against.
 */
object XrayConfigBuilder {

    /** Outbound tags from a source config that mean "don't use the proxy" — mapped to this
     * app's own "direct" (freedom) outbound when carrying routing rules over (see [build]). */
    private val DIRECT_LIKE_TAGS = setOf("direct", "freedom", "blackhole", "block", "dns", "reject")

    /**
     * @param routing the source config's top-level "routing" object (domainStrategy + rules),
     * if any — e.g. a split-tunnel config that routes only specific game domains/IPs through the
     * proxy and sends everything else "direct". Rule content (domain/ip/port/network matchers)
     * is copied through as-is since Xray-core itself understands and evaluates it; only each
     * rule's outboundTag is remapped, since this app always builds exactly two outbounds, always
     * tagged "proxy" and "direct" — the source config may have used different tag names.
     */
    fun build(outbound: ProxyOutbound, socksPort: Int, routing: JSONObject? = null): String {
        val root = JSONObject()
        root.put("log", JSONObject().put("loglevel", "warning"))

        val inbound = JSONObject()
            .put("tag", "socks-in")
            .put("listen", "127.0.0.1")
            .put("port", socksPort)
            .put("protocol", "socks")
            .put("settings", JSONObject().put("auth", "noauth").put("udp", true))
        root.put("inbounds", JSONArray().put(inbound))

        val out = JSONObject()
            .put("tag", "proxy")
            .put("protocol", outbound.protocol)
            .put("settings", buildSettings(outbound))
        buildStreamSettings(outbound)?.let { out.put("streamSettings", it) }

        val direct = JSONObject().put("tag", "direct").put("protocol", "freedom")
        root.put("outbounds", JSONArray().put(out).put(direct))

        buildRouting(routing)?.let { root.put("routing", it) }

        return root.toString(2)
    }

    private fun buildRouting(routing: JSONObject?): JSONObject? {
        val rules = routing?.optJSONArray("rules") ?: return null
        if (rules.length() == 0) return null

        val remappedRules = JSONArray()
        for (i in 0 until rules.length()) {
            val srcRule = rules.optJSONObject(i) ?: continue
            // Deep-copy so we never mutate the caller's JSON, then just swap the outboundTag —
            // every other field (domain/ip/port/network matchers) is Xray's own native rule
            // syntax and is passed through completely unchanged.
            val rule = JSONObject(srcRule.toString())
            val srcTag = srcRule.optString("outboundTag")
            rule.put("outboundTag", if (srcTag.lowercase() in DIRECT_LIKE_TAGS) "direct" else "proxy")
            remappedRules.put(rule)
        }
        if (remappedRules.length() == 0) return null

        return JSONObject()
            .put("domainStrategy", routing.optString("domainStrategy", "AsIs").ifBlank { "AsIs" })
            .put("rules", remappedRules)
    }

    private fun buildSettings(o: ProxyOutbound): JSONObject = when (o.protocol) {
        "vmess" -> JSONObject().put(
            "vnext",
            JSONArray().put(
                JSONObject()
                    .put("address", o.address)
                    .put("port", o.port)
                    .put(
                        "users",
                        JSONArray().put(
                            JSONObject()
                                .put("id", requireField(o.uuid, "vmess user id"))
                                .put("alterId", o.alterId)
                                .put("security", o.vmessSecurity),
                        ),
                    ),
            ),
        )

        "vless" -> JSONObject().put(
            "vnext",
            JSONArray().put(
                JSONObject()
                    .put("address", o.address)
                    .put("port", o.port)
                    .put(
                        "users",
                        JSONArray().put(
                            JSONObject()
                                .put("id", requireField(o.uuid, "vless user id"))
                                .put("encryption", "none")
                                .apply { o.flow?.let { put("flow", it) } },
                        ),
                    ),
            ),
        )

        "trojan" -> JSONObject().put(
            "servers",
            JSONArray().put(
                JSONObject()
                    .put("address", o.address)
                    .put("port", o.port)
                    .put("password", requireField(o.password, "trojan password")),
            ),
        )

        "shadowsocks" -> JSONObject().put(
            "servers",
            JSONArray().put(
                JSONObject()
                    .put("address", o.address)
                    .put("port", o.port)
                    .put("method", requireField(o.ssMethod, "shadowsocks cipher method"))
                    .put("password", requireField(o.password, "shadowsocks password")),
            ),
        )

        "socks" -> {
            val server = JSONObject().put("address", o.address).put("port", o.port)
            if (o.username != null) {
                server.put(
                    "users",
                    JSONArray().put(JSONObject().put("user", o.username).put("pass", o.password ?: "")),
                )
            }
            JSONObject().put("servers", JSONArray().put(server))
        }

        else -> throw ConfigParseException("Unsupported protocol for the Xray engine: ${o.protocol}")
    }

    private fun buildStreamSettings(o: ProxyOutbound): JSONObject? {
        if (o.network == "tcp" && o.security == "none") return null
        val s = JSONObject().put("network", o.network)

        when (o.network) {
            "ws" -> s.put(
                "wsSettings",
                JSONObject().apply {
                    put("path", o.wsPath ?: "/")
                    o.wsHost?.let { put("headers", JSONObject().put("Host", it)) }
                },
            )
            "grpc" -> s.put("grpcSettings", JSONObject().put("serviceName", o.grpcServiceName ?: ""))
        }

        when (o.security) {
            "tls" -> {
                s.put("security", "tls")
                s.put(
                    "tlsSettings",
                    JSONObject().apply {
                        put("serverName", o.sni ?: o.address)
                        put("allowInsecure", o.allowInsecure)
                        o.alpn?.let { put("alpn", JSONArray(it)) }
                        o.fingerprint?.let { put("fingerprint", it) }
                    },
                )
            }
            "reality" -> {
                s.put("security", "reality")
                s.put(
                    "realitySettings",
                    JSONObject().apply {
                        put("serverName", o.sni ?: o.address)
                        o.fingerprint?.let { put("fingerprint", it) }
                        put("publicKey", o.realityPublicKey ?: "")
                        o.realityShortId?.let { put("shortId", it) }
                        put("spiderX", o.realitySpiderX ?: "")
                    },
                )
            }
        }
        return s
    }

    private fun requireField(value: String?, what: String): String =
        value?.takeIf { it.isNotBlank() } ?: throw ConfigParseException("Missing $what")
}
