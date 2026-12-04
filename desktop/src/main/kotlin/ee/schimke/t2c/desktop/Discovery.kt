package ee.schimke.t2c.desktop

import java.io.Closeable
import java.net.Inet4Address
import java.net.NetworkInterface
import javax.jmdns.JmDNS
import javax.jmdns.ServiceEvent
import javax.jmdns.ServiceListener
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/** A Cast receiver on the network, from its `_googlecast._tcp` record. */
data class CastDevice(
  /** The receiver's stable id (the TXT `id`). */
  val id: String,
  /** What its owner named it (`fn`). */
  val name: String,
  /** Its model (`md`), which says what it decodes. */
  val model: String?,
  val host: String,
  val port: Int = 8009,
  /** The capability bits (`ca`): 1 is video out. */
  val capabilities: Int = VIDEO_OUT,
) {
  val videoOut: Boolean
    get() = capabilities and VIDEO_OUT != 0

  companion object {
    const val VIDEO_OUT = 1

    /** A device from a service's TXT values, or null without an address. */
    fun from(txt: (String) -> String?, host: String?, port: Int, serviceName: String): CastDevice? {
      host ?: return null
      return CastDevice(
        id = txt("id") ?: serviceName,
        name = txt("fn") ?: serviceName,
        model = txt("md"),
        host = host,
        port = port.takeIf { it > 0 } ?: 8009,
        capabilities = txt("ca")?.toIntOrNull() ?: VIDEO_OUT,
      )
    }
  }
}

/**
 * Finds Cast receivers with mDNS, on every IPv4 interface that is up (a laptop is often on both
 * Wi-Fi and Ethernet, or a VPN that would otherwise be picked).
 */
class Discovery : Closeable {
  private val _devices = MutableStateFlow<List<CastDevice>>(emptyList())
  val devices: StateFlow<List<CastDevice>> = _devices
  private val running = mutableListOf<JmDNS>()

  private val listener =
    object : ServiceListener {
      override fun serviceAdded(event: ServiceEvent) {
        event.dns.requestServiceInfo(event.type, event.name, 3000)
      }

      override fun serviceRemoved(event: ServiceEvent) {
        _devices.update { list ->
          list.filterNot { it.name == txtName(event) || it.id == event.name }
        }
      }

      override fun serviceResolved(event: ServiceEvent) {
        val info = event.info
        val host = info.inet4Addresses.firstOrNull()?.hostAddress ?: return
        val device =
          CastDevice.from({ info.getPropertyString(it) }, host, info.port, event.name) ?: return
        _devices.update { list ->
          (list.filterNot { it.id == device.id } + device).sortedBy { it.name }
        }
      }

      private fun txtName(event: ServiceEvent): String? = event.info?.getPropertyString("fn")
    }

  fun start() {
    val addresses =
      NetworkInterface.getNetworkInterfaces()
        .toList()
        .filter {
          runCatching { it.isUp && !it.isLoopback && it.supportsMulticast() }.getOrDefault(false)
        }
        .flatMap { it.inetAddresses.toList() }
        .filterIsInstance<Inet4Address>()
    for (address in addresses) {
      val thread =
        Thread(
          {
            runCatching {
              val dns = JmDNS.create(address)
              synchronized(running) { running += dns }
              dns.addServiceListener(SERVICE, listener)
            }
          },
          "mdns-${address.hostAddress}",
        )
      thread.isDaemon = true
      thread.start()
    }
  }

  /** A receiver typed in by address, for networks that block multicast. */
  fun add(device: CastDevice) {
    _devices.update { list -> list.filterNot { it.id == device.id } + device }
  }

  override fun close() {
    val all = synchronized(running) { running.toList().also { running.clear() } }
    all.forEach { dns -> Thread { runCatching { dns.close() } }.apply { isDaemon = true }.start() }
  }

  companion object {
    const val SERVICE = "_googlecast._tcp.local."
  }
}
