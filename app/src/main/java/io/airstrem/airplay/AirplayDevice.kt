package io.airstrem.airplay

/** Sender-side receiver model retained from the AirBridge protocol core. */
data class AirplayDevice(
    val name: String,
    val host: String,
    val port: Int,
)