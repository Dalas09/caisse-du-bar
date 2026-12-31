package expo.modules.escposprinter

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.util.Base64
import expo.modules.kotlin.exception.CodedException
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

// Imprimantes ESC/POS (Epson TM-T20III et autres) par câble USB (adaptateur OTG) ou par le réseau (port 9100).
// Les fonctions asynchrones s'exécutent hors du fil principal : on peut y attendre l'imprimante.
class EscposPrinterModule : Module() {
  private val context: Context
    get() = appContext.reactContext ?: throw CodedException("NO_CONTEXT", "Application non prête", null)

  private val usb: UsbManager
    get() = context.getSystemService(Context.USB_SERVICE) as UsbManager

  private fun id(d: UsbDevice) = "usb:%04x:%04x".format(d.vendorId, d.productId)

  private fun outEndpoint(d: UsbDevice): Pair<UsbInterface, UsbEndpoint>? {
    var fallback: Pair<UsbInterface, UsbEndpoint>? = null
    for (i in 0 until d.interfaceCount) {
      val intf = d.getInterface(i)
      for (e in 0 until intf.endpointCount) {
        val ep = intf.getEndpoint(e)
        if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK && ep.direction == UsbConstants.USB_DIR_OUT) {
          if (intf.interfaceClass == UsbConstants.USB_CLASS_PRINTER) return Pair(intf, ep)
          if (fallback == null) fallback = Pair(intf, ep)
        }
      }
    }
    return fallback
  }

  private fun label(d: UsbDevice): String {
    val name = try { listOfNotNull(d.manufacturerName, d.productName).joinToString(" ").trim() } catch (e: Exception) { "" }
    return name.ifEmpty { if (d.vendorId == 0x04b8) "Imprimante Epson (USB)" else "Imprimante USB" }
  }

  private fun askPermission(d: UsbDevice): Boolean {
    if (usb.hasPermission(d)) return true
    val action = context.packageName + ".USB_PERMISSION"
    val latch = CountDownLatch(1)
    var granted = false
    val receiver = object : BroadcastReceiver() {
      override fun onReceive(c: Context, intent: Intent) {
        if (intent.action == action) {
          granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
          latch.countDown()
        }
      }
    }
    val filter = IntentFilter(action)
    if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
    else context.registerReceiver(receiver, filter)
    try {
      val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
      val pi = PendingIntent.getBroadcast(context, 0, Intent(action).setPackage(context.packageName), flags)
      usb.requestPermission(d, pi)
      latch.await(60, TimeUnit.SECONDS)
    } finally {
      try { context.unregisterReceiver(receiver) } catch (e: Exception) {}
    }
    return granted || usb.hasPermission(d)
  }

  override fun definition() = ModuleDefinition {
    Name("EscposPrinter")

    // Imprimantes branchées en USB : seulement les appareils qui acceptent des données (point de sortie « bulk »).
    AsyncFunction("usbList") {
      usb.deviceList.values.filter { outEndpoint(it) != null }.map {
        mapOf("name" to label(it), "address" to id(it), "epson" to (it.vendorId == 0x04b8))
      }
    }

    AsyncFunction("usbPrint") { address: String, base64: String ->
      val list = usb.deviceList.values
      val d = list.firstOrNull { id(it) == address }
        ?: list.firstOrNull { outEndpoint(it) != null && it.vendorId == 0x04b8 }
        ?: throw CodedException("USB_NOT_FOUND", "Imprimante USB introuvable", null)
      if (!askPermission(d)) throw CodedException("USB_DENIED", "Autorisation USB refusée", null)
      val found = outEndpoint(d) ?: throw CodedException("USB_NO_OUT", "Appareil USB non compatible", null)
      val intf = found.first
      val ep = found.second
      val conn = usb.openDevice(d) ?: throw CodedException("USB_OPEN", "Ouverture USB impossible", null)
      try {
        if (!conn.claimInterface(intf, true)) throw CodedException("USB_CLAIM", "Imprimante USB occupée", null)
        val bytes = Base64.decode(base64, Base64.DEFAULT)
        var off = 0
        while (off < bytes.size) {
          val len = minOf(4096, bytes.size - off)
          val n = conn.bulkTransfer(ep, bytes, off, len, 5000)
          if (n <= 0) throw CodedException("USB_WRITE", "Envoi USB interrompu", null)
          off += n
        }
        conn.releaseInterface(intf)
      } finally {
        conn.close()
      }
      true
    }

    AsyncFunction("netPrint") { host: String, port: Int, base64: String ->
      val bytes = Base64.decode(base64, Base64.DEFAULT)
      Socket().use { s ->
        s.connect(InetSocketAddress(host, port), 5000)
        s.soTimeout = 5000
        val out = s.getOutputStream()
        out.write(bytes)
        out.flush()
      }
      true
    }
  }
}
