package com.dirhttp.app.server

data class ServerState(
    val status: Status = Status.STOPPED,
    val port: Int = 0,
    val baseUrl: String? = null,
    val error: String? = null
) {
    enum class Status {
        STOPPED,
        STARTING,
        RUNNING,
        ERROR
    }
}

object ServerStateHolder {
    @Volatile
    var current: ServerState = ServerState()
}
