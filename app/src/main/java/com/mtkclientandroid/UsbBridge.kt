
package com.mtkclientandroid

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * USB Host surface used by androidusblib.py via Chaquopy.
 * Permission dialogs must be requested from an Activity first.
 */
object UsbBridge {
    private const val TAG = "UsbBridge"

    private var appContext: Context? = null
    private var manager: UsbManager? = null

    private var device: UsbDevice? = null
    private var connection: UsbDeviceConnection? = null
    private var iface: UsbInterface? = null
    private var epIn: UsbEndpoint? = null
    private var epOut: UsbEndpoint? = null

    @Volatile
    private var lastStatus: String = "not initialized"

    @JvmStatic
    fun init(context: Context) {
        appContext = context.applicationContext
        manager = appContext?.getSystemService(Context.USB_SERVICE) as? UsbManager
        lastStatus = "initialized"
    }

    @JvmStatic
    fun getLastStatus(): String = lastStatus

    @JvmStatic
    fun getVid(): Int = device?.vendorId ?: -1

    @JvmStatic
    fun getPid(): Int = device?.productId ?: -1

    private fun findDevice(vid: Int, pid: Int): UsbDevice? =
        manager?.deviceList?.values?.firstOrNull {
            it.vendorId == vid && it.productId == pid
        }

    private fun hasBulkPair(itf: UsbInterface): Boolean {
        var hasIn = false
        var hasOut = false

        for (i in 0 until itf.endpointCount) {
            val ep = itf.getEndpoint(i)

            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                if (ep.direction == UsbConstants.USB_DIR_IN) {
                    hasIn = true
                }
                if (ep.direction == UsbConstants.USB_DIR_OUT) {
                    hasOut = true
                }
            }
        }

        return hasIn && hasOut
    }

    private fun describeInterface(itf: UsbInterface, index: Int): String {
        val endpoints = mutableListOf<String>()

        for (i in 0 until itf.endpointCount) {
            val ep = itf.getEndpoint(i)

            val direction = when (ep.direction) {
                UsbConstants.USB_DIR_IN -> "IN"
                UsbConstants.USB_DIR_OUT -> "OUT"
                else -> "UNKNOWN"
            }

            val type = when (ep.type) {
                UsbConstants.USB_ENDPOINT_XFER_BULK -> "BULK"
                UsbConstants.USB_ENDPOINT_XFER_CONTROL -> "CONTROL"
                UsbConstants.USB_ENDPOINT_XFER_INT -> "INTERRUPT"
                UsbConstants.USB_ENDPOINT_XFER_ISOC -> "ISO"
                else -> "UNKNOWN"
            }

            endpoints.add(
                "$type-$direction addr=0x${ep.address.toString(16)} max=${ep.maxPacketSize}"
            )
        }

        return "index=$index id=${itf.id} " +
            "class=0x${itf.interfaceClass.toString(16)} " +
            "subclass=0x${itf.interfaceSubclass.toString(16)} " +
            "protocol=0x${itf.interfaceProtocol.toString(16)} " +
            "endpoints=[${endpoints.joinToString("; ")}]"
    }

    @JvmStatic
    fun detectDevices(): String {
        val arr = JSONArray()

        manager?.deviceList?.values?.forEach { d ->
            val o = JSONObject()

            o.put("vid", d.vendorId)
            o.put("pid", d.productId)
            o.put("name", d.deviceName)
            o.put("interfaces", d.interfaceCount)
            o.put("hasPermission", manager?.hasPermission(d) == true)

            val ifaces = JSONArray()

            for (i in 0 until d.interfaceCount) {
                val itf = d.getInterface(i)

                var bulkIn = 0
                var bulkOut = 0

                for (e in 0 until itf.endpointCount) {
                    val ep = itf.getEndpoint(e)

                    if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                        if (ep.direction == UsbConstants.USB_DIR_IN) {
                            bulkIn++
                        } else if (ep.direction == UsbConstants.USB_DIR_OUT) {
                            bulkOut++
                        }
                    }
                }

                val io = JSONObject()
                io.put("index", i)
                io.put("id", itf.id)
                io.put("class", itf.interfaceClass)
                io.put("subclass", itf.interfaceSubclass)
                io.put("protocol", itf.interfaceProtocol)
                io.put("bulkIn", bulkIn)
                io.put("bulkOut", bulkOut)
                io.put("hasBulkPair", hasBulkPair(itf))
                io.put("description", describeInterface(itf, i))

                ifaces.put(io)
            }

            o.put("ifaceDetail", ifaces)
            arr.put(o)
        }

        return arr.toString()
    }

    @JvmStatic
    fun hasPermission(vid: Int, pid: Int): Boolean {
        val d = findDevice(vid, pid) ?: return false
        return manager?.hasPermission(d) ?: false
    }

    @JvmStatic
    fun connect(portConfigJson: String, devClass: Int): Boolean {
        close(false)

        val mgr = manager
        if (mgr == null) {
            lastStatus = "UsbManager is null (init not called?)"
            Log.e(TAG, lastStatus)
            return false
        }

        val configs = JSONArray(portConfigJson)
        var found: UsbDevice? = null
        var wantIface = -1

        loop@ for (i in 0 until configs.length()) {
            val c = configs.getJSONArray(i)
            val vid = c.getInt(0)
            val pid = c.getInt(1)
            val ifaceNum = if (c.length() > 2) c.getInt(2) else -1

            val d = findDevice(vid, pid)
            if (d != null) {
                found = d
                wantIface = ifaceNum
                break@loop
            }
        }

        if (found == null) {
            found = mgr.deviceList?.values?.firstOrNull {
                it.vendorId == 0x0E8D
            }
            wantIface = -1
        }

        val dev = found
        if (dev == null) {
            lastStatus = "No MTK USB device attached"
            Log.w(TAG, lastStatus)
            return false
        }

        if (!mgr.hasPermission(dev)) {
            lastStatus = "No USB permission for ${dev.deviceName}"
            Log.w(TAG, lastStatus)
            return false
        }

        val conn = mgr.openDevice(dev)
        if (conn == null) {
            lastStatus = "openDevice() failed for ${dev.deviceName}"
            Log.w(TAG, lastStatus)
            return false
        }

        try {
            if (dev.configurationCount > 0) {
                val cfg = dev.getConfiguration(0)
                val okCfg = conn.setConfiguration(cfg)
                Log.i(TAG, "setConfiguration(0) -> $okCfg")
            }
        } catch (e: Exception) {
            Log.w(TAG, "setConfiguration: ${e.message}")
        }

        var selectedIface: UsbInterface? = null
        var selectedIndex = -1

        // First preference: configured interface, but only if it has
        // both bulk IN and bulk OUT endpoints.
        if (wantIface in 0 until dev.interfaceCount) {
            val preferred = dev.getInterface(wantIface)

            if (hasBulkPair(preferred)) {
                selectedIface = preferred
                selectedIndex = wantIface
            } else {
                Log.w(
                    TAG,
                    "Preferred interface $wantIface has no complete bulk pair; searching alternatives"
                )
            }
        }

        // Second preference: matching interface class with a bulk pair.
        if (selectedIface == null) {
            for (i in 0 until dev.interfaceCount) {
                val candidate = dev.getInterface(i)

                if (
                    (devClass == -1 || candidate.interfaceClass == devClass) &&
                    hasBulkPair(candidate)
                ) {
                    selectedIface = candidate
                    selectedIndex = i
                    break
                }
            }
        }

        // Last fallback: any interface with both bulk directions.
        if (selectedIface == null) {
            for (i in 0 until dev.interfaceCount) {
                val candidate = dev.getInterface(i)

                if (hasBulkPair(candidate)) {
                    selectedIface = candidate
                    selectedIndex = i
                    Log.i(TAG, "Using fallback bulk interface index=$i")
                    break
                }
            }
        }

        if (selectedIface == null) {
            lastStatus =
                "No interface with both bulk IN and OUT on ${dev.deviceName}"

            Log.w(TAG, lastStatus)
            conn.close()
            return false
        }

        Log.i(TAG, "Selected ${describeInterface(selectedIface, selectedIndex)}")

        if (!conn.claimInterface(selectedIface, true)) {
            lastStatus = "claimInterface(${selectedIface.id}) failed"
            Log.w(TAG, lastStatus)
            conn.close()
            return false
        }

        var inEp: UsbEndpoint? = null
        var outEp: UsbEndpoint? = null

        for (i in 0 until selectedIface.endpointCount) {
            val ep = selectedIface.getEndpoint(i)

            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                if (ep.direction == UsbConstants.USB_DIR_IN) {
                    inEp = ep
                } else if (ep.direction == UsbConstants.USB_DIR_OUT) {
                    outEp = ep
                }
            }
        }

        if (inEp == null || outEp == null) {
            lastStatus = "Bulk endpoints unavailable after interface selection"
            Log.w(TAG, lastStatus)
            conn.releaseInterface(selectedIface)
            conn.close()
            return false
        }

        device = dev
        connection = conn
        iface = selectedIface
        epIn = inEp
        epOut = outEp

        lastStatus =
            "connected vid=0x${dev.vendorId.toString(16)} " +
            "pid=0x${dev.productId.toString(16)} " +
            "iface[$selectedIndex] id=${selectedIface.id} " +
            "class=0x${selectedIface.interfaceClass.toString(16)} " +
            "epIn=0x${inEp.address.toString(16)} " +
            "epOut=0x${outEp.address.toString(16)}"

        Log.i(TAG, lastStatus)
        return true
    }

    @JvmStatic
    fun close(reset: Boolean) {
        try {
            iface?.let {
                connection?.releaseInterface(it)
            }
            connection?.close()
        } catch (e: Exception) {
            Log.w(TAG, "close() error: ${e.message}")
        }

        connection = null
        iface = null
        epIn = null
        epOut = null
        device = null
        lastStatus = "closed"
    }

    @JvmStatic
    fun abort() {
        close(false)
    }

    @JvmStatic
    fun isConnected(): Boolean =
        connection != null && epIn != null && epOut != null

    @JvmStatic
    fun getMaxPacketIn(): Int = epIn?.maxPacketSize ?: 0

    @JvmStatic
    fun getMaxPacketOut(): Int = epOut?.maxPacketSize ?: 0

    @JvmStatic
    fun bulkWrite(data: ByteArray, timeout: Int): Int {
        if (UiBridge.isCancelled()) return -1

        val conn = connection ?: return -1
        val ep = epOut ?: return -1

        val n = conn.bulkTransfer(ep, data, data.size, timeout)

        if (n < 0) {
            Log.w(TAG, "bulkWrite failed n=$n len=${data.size} timeout=$timeout")
        }

        return n
    }

    @JvmStatic
    fun bulkRead(length: Int, timeout: Int): ByteArray {
        if (UiBridge.isCancelled()) return ByteArray(0)

        val conn = connection ?: return ByteArray(0)
        val ep = epIn ?: return ByteArray(0)

        val buf = ByteArray(length.coerceAtLeast(1))
        val n = conn.bulkTransfer(ep, buf, buf.size, timeout)

        return if (n > 0) buf.copyOf(n) else ByteArray(0)
    }

    @JvmStatic
    fun controlTransferOut(
        requestType: Int,
        request: Int,
        value: Int,
        index: Int,
        data: ByteArray,
        timeout: Int
    ): Int {
        val conn = connection ?: return -1

        return conn.controlTransfer(
            requestType,
            request,
            value,
            index,
            data,
            data.size,
            timeout
        )
    }

    @JvmStatic
    fun controlTransferIn(
        requestType: Int,
        request: Int,
        value: Int,
        index: Int,
        length: Int,
        timeout: Int
    ): ByteArray {
        val conn = connection ?: return ByteArray(0)
        val buf = ByteArray(length.coerceAtLeast(0))

        if (buf.isEmpty()) return buf

        val n = conn.controlTransfer(
            requestType,
            request,
            value,
            index,
            buf,
            buf.size,
            timeout
        )

        return if (n > 0) buf.copyOf(n) else ByteArray(0)
    }
}
