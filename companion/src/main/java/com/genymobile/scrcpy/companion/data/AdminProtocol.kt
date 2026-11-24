package com.genymobile.scrcpy.companion.data

/**
 * Pure-Kotlin JSON parser and validator for the loopback AdminServer line protocol.
 * Zero Android dependencies so it is directly unit-tested on the JVM.
 */
object AdminProtocol {

    fun isValidToken(token: String): Boolean {
        val trimmed = token.trim()
        if (trimmed.length < 32 || trimmed.length > 128) return false
        return trimmed.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
    }

    fun formatShortFingerprint(hex: String): String {
        val clean = hex.replace(":", "").lowercase()
        val prefix = if (clean.length > 16) clean.substring(0, 16) else clean
        return prefix.chunked(4).joinToString(":")
    }

    fun parseStatus(json: String): DaemonStatus? {
        val obj = parseObject(json) ?: return null
        if (obj["ok"] != true && !obj.containsKey("armed")) return null
        return statusFromMap(obj)
    }

    fun parseClients(json: String): List<PairedClient>? {
        val obj = parseObject(json) ?: return null
        if (obj["ok"] != true) return null
        @Suppress("UNCHECKED_CAST")
        val arr = obj["clients"] as? List<Any?> ?: return emptyList()
        return arr.mapNotNull { item ->
            @Suppress("UNCHECKED_CAST")
            val m = item as? Map<String, Any?> ?: return@mapNotNull null
            val fp = m["fp"] as? String ?: return@mapNotNull null
            val label = (m["label"] as? String).orEmpty().ifBlank { "paired-client" }
            PairedClient(fingerprint = fp, label = label)
        }
    }

    fun parseAuditList(json: String): List<AuditEntry>? {
        val obj = parseObject(json) ?: return null
        if (obj["ok"] != true) return null
        @Suppress("UNCHECKED_CAST")
        val arr = obj["entries"] as? List<Any?> ?: return emptyList()
        return arr.mapNotNull { item ->
            @Suppress("UNCHECKED_CAST")
            val m = item as? Map<String, Any?> ?: return@mapNotNull null
            auditFromMap(m)
        }
    }

    fun parsePushEvent(json: String): PushEvent? {
        val obj = parseObject(json) ?: return null
        return when (obj["event"] as? String) {
            "STATE" -> {
                @Suppress("UNCHECKED_CAST")
                val statusMap = obj["status"] as? Map<String, Any?> ?: return null
                statusFromMap(statusMap)?.let { PushEvent.StateUpdate(it) }
            }
            "AUDIT" -> {
                @Suppress("UNCHECKED_CAST")
                val entryMap = obj["entry"] as? Map<String, Any?> ?: return null
                auditFromMap(entryMap)?.let { PushEvent.AuditUpdate(it) }
            }
            else -> null
        }
    }

    fun parseBooleanField(json: String, field: String): Boolean? {
        val obj = parseObject(json) ?: return null
        if (obj["ok"] != true) return null
        return obj[field] as? Boolean
    }

    fun parseErrorField(json: String): String? {
        val obj = parseObject(json) ?: return null
        return obj["error"] as? String
    }

    private fun statusFromMap(map: Map<String, Any?>): DaemonStatus? {
        val armed = map["armed"] as? Boolean ?: return null
        val tlsPort = (map["tlsPort"] as? Long)?.toInt() ?: 27183
        val mdnsName = (map["mdnsName"] as? String).orEmpty()
        val pairedCount = (map["pairedCount"] as? Long)?.toInt() ?: 0
        val uptimeMs = (map["uptimeMs"] as? Long) ?: 0L
        val serverSpki = (map["serverSpki"] as? String).orEmpty()

        @Suppress("UNCHECKED_CAST")
        val sessMap = map["activeSession"] as? Map<String, Any?>
        val session = if (sessMap != null) {
            ActiveSession(
                label = (sessMap["label"] as? String).orEmpty().ifBlank { "paired-client" },
                fingerprintPrefix = (sessMap["fp"] as? String).orEmpty(),
                remoteIp = (sessMap["ip"] as? String).orEmpty(),
                startedAtMs = (sessMap["startedAtMs"] as? Long) ?: 0L,
            )
        } else {
            null
        }
        return DaemonStatus(
            armed = armed,
            tlsPort = tlsPort,
            mdnsName = mdnsName,
            pairedCount = pairedCount,
            uptimeMs = uptimeMs,
            activeSession = session,
            serverSpki = serverSpki,
        )
    }

    private fun auditFromMap(map: Map<String, Any?>): AuditEntry? {
        val id = map["id"] as? Long ?: return null
        val ts = map["ts"] as? Long ?: return null
        val type = map["type"] as? String ?: return null
        return AuditEntry(
            id = id,
            timestampMs = ts,
            type = type,
            ip = (map["ip"] as? String).orEmpty(),
            label = (map["label"] as? String).orEmpty(),
            fingerprintPrefix = (map["fp"] as? String).orEmpty(),
            detail = (map["detail"] as? String).orEmpty(),
        )
    }

    internal fun parseObject(input: String): Map<String, Any?>? {
        val parser = JsonScanner(input)
        val value = parser.readValue() ?: return null
        parser.skipWs()
        if (!parser.isAtEnd()) return null
        @Suppress("UNCHECKED_CAST")
        return value as? Map<String, Any?>
    }

    private class JsonScanner(private val s: String) {
        private var pos = 0

        fun isAtEnd(): Boolean = pos >= s.length

        fun skipWs() {
            while (pos < s.length && s[pos].isWhitespace()) pos++
        }

        fun readValue(): Any? {
            skipWs()
            if (pos >= s.length) return null
            return when (s[pos]) {
                '{' -> readObject()
                '[' -> readArray()
                '"' -> readString()
                't' -> readLiteral("true", true)
                'f' -> readLiteral("false", false)
                'n' -> readLiteral("null", null)
                '-', in '0'..'9' -> readNumber()
                else -> null
            }
        }

        private fun readLiteral(lit: String, value: Any?): Any? {
            if (!s.startsWith(lit, pos)) return null
            pos += lit.length
            return value
        }

        private fun readObject(): Map<String, Any?>? {
            pos++ // '{'
            skipWs()
            val map = LinkedHashMap<String, Any?>()
            if (pos < s.length && s[pos] == '}') {
                pos++
                return map
            }
            while (pos < s.length) {
                skipWs()
                if (pos >= s.length || s[pos] != '"') return null
                val key = readString() ?: return null
                skipWs()
                if (pos >= s.length || s[pos] != ':') return null
                pos++
                skipWs()
                val hadNull = s.startsWith("null", pos)
                val value = readValue()
                if (value == null && !hadNull) return null
                map[key] = value
                skipWs()
                if (pos >= s.length) return null
                when (s[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> return null
                }
            }
            return null
        }

        private fun readArray(): List<Any?>? {
            pos++ // '['
            skipWs()
            val list = ArrayList<Any?>()
            if (pos < s.length && s[pos] == ']') {
                pos++
                return list
            }
            while (pos < s.length) {
                skipWs()
                val hadNull = s.startsWith("null", pos)
                val value = readValue()
                if (value == null && !hadNull) return null
                list.add(value)
                skipWs()
                if (pos >= s.length) return null
                when (s[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> return null
                }
            }
            return null
        }

        private fun readString(): String? {
            if (pos >= s.length || s[pos] != '"') return null
            pos++
            val sb = StringBuilder()
            while (pos < s.length) {
                val c = s[pos++]
                if (c == '"') return sb.toString()
                if (c == '\\') {
                    if (pos >= s.length) return null
                    when (val esc = s[pos++]) {
                        '"', '\\', '/' -> sb.append(esc)
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            if (pos + 4 > s.length) return null
                            val code = s.substring(pos, pos + 4).toIntOrNull(16) ?: return null
                            sb.append(code.toChar())
                            pos += 4
                        }
                        else -> return null
                    }
                } else {
                    sb.append(c)
                }
            }
            return null
        }

        private fun readNumber(): Long? {
            val start = pos
            if (s[pos] == '-') pos++
            while (pos < s.length && s[pos] in '0'..'9') pos++
            if (pos == start) return null
            return s.substring(start, pos).toLongOrNull()
        }
    }
}
