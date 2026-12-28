package com.example.data

enum class ServerMode(val storageKey: String) {
    BOTH("both"),
    WEB_CLIENT("web_client"),
    WEBDAV_ONLY("webdav_only");

    val webClientEnabled: Boolean
        get() = this == BOTH || this == WEB_CLIENT

    val webDavEnabled: Boolean
        get() = this == BOTH || this == WEBDAV_ONLY

    companion object {
        fun fromKey(key: String?): ServerMode =
            entries.firstOrNull { it.storageKey == key } ?: BOTH
    }
}
