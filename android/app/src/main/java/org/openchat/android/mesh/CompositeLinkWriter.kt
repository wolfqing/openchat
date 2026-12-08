package org.openchat.android.mesh

/**
 * Multi-transport [LinkWriter] that routes each `linkId` to its owning link layer by prefix:
 * - `"c:"` / `"p:"` -> BLE central/peripheral ([BleTransport])
 * - `"lan:"` -> local Wi-Fi / hotspot LAN transport ([LanTransport])
 * - Future `"sle:"` -> HarmonyOS native NearLink transport
 */
class CompositeLinkWriter(
    private val routes: List<Pair<String, LinkWriter>>,
) : LinkWriter {
    private fun routeFor(linkId: String): LinkWriter? =
        routes.firstOrNull { (prefix, _) -> linkId.startsWith(prefix) }?.second

    override fun write(linkId: String, bytes: ByteArray) {
        routeFor(linkId)?.write(linkId, bytes)
    }

    override fun pending(linkId: String): Int =
        routeFor(linkId)?.pending(linkId) ?: 0

    override fun close(linkId: String) {
        routeFor(linkId)?.close(linkId)
    }
}
