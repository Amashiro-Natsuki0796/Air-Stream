package io.airstrem.discovery

import java.net.InetAddress

/** A receiver advertised through either AirPlay or RAOP DNS-SD. */
data class AirPlayDevice(
    val id: String,
    val name: String,
    val host: InetAddress,
    val port: Int,
    val serviceTypes: Set<String>,
) {
    val isAirPlay2Candidate: Boolean
        get() = AIRPLAY_SERVICE in serviceTypes

    companion object {
        const val AIRPLAY_SERVICE = "_airplay._tcp."
        const val RAOP_SERVICE = "_raop._tcp."
    }
}