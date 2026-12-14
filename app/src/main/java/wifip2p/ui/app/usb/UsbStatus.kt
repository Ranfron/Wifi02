package wifip2p.ui.app.usb

/** What the USB port of this phone is doing, from "nothing" up to "a network over the cable is ready". */
enum class UsbState {
    /** Nothing is plugged into the USB port. */
    NONE,

    /** A cable is plugged in and the other end is a computer or charger-like host, or tethering is not on yet. */
    CABLE,

    /** Another phone (or device) is attached to THIS phone as USB host: the other phone must switch USB tethering on. */
    HOST_PEER,

    /** This phone offers USB tethering over the cable, but no network address is visible yet. */
    TETHER_ON,

    /** The cable is a network (an interface with a local address): big files and the QR code can use it. */
    NETWORK
}

/** Everything that tells something about the cable, collected without deciding anything. */
data class UsbSignals(
    /** The system says a USB connection exists (USB_STATE broadcast: connected). */
    val usbConnected: Boolean = false,
    /** The USB_STATE broadcast says the tethering function (rndis / ncm) is on. */
    val tetherFunction: Boolean = false,
    /** Devices attached to this phone as USB host (the other phone shows up here). */
    val hostDevices: Int = 0,
    /** The battery service says the power comes through USB. */
    val pluggedUsb: Boolean = false,
    val interfaces: List<NetIface> = emptyList()
)

object UsbStatus {

    /** The most useful true statement about the cable. Pure, so each case is tested. */
    fun decide(signals: UsbSignals): UsbState = when {
        hasCableNetwork(signals) -> UsbState.NETWORK
        signals.tetherFunction -> UsbState.TETHER_ON
        signals.hostDevices > 0 -> UsbState.HOST_PEER
        signals.usbConnected || signals.pluggedUsb -> UsbState.CABLE
        else -> UsbState.NONE
    }

    /**
     * An interface with a local address counts as the cable when its name is one that is really used for USB networks, or
     * (an unusual name) when the system also says that something is plugged in: some phones name their MOBILE DATA
     * interface in a way that looks like Ethernet and gives it a private address.
     */
    private fun hasCableNetwork(signals: UsbSignals): Boolean {
        val candidates = UsbNet.usbInterfaces(signals.interfaces)
        if (candidates.isEmpty()) return false
        val somethingPlugged = signals.usbConnected || signals.tetherFunction || signals.hostDevices > 0 || signals.pluggedUsb
        return candidates.any { UsbNet.isStrongUsbName(it.name) } || somethingPlugged
    }
}
