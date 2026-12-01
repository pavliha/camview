package com.pavliha.camview

import android.content.Context
import android.hardware.usb.UsbManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.lang.reflect.Proxy
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

object Tethering {
    data class Adapter(val id: String, val chip: String)

    private const val TAG = "CamView"
    private const val TETHERING_ETHERNET = 5
    private val WIRED = Regex("^(eth|usb|rndis)\\d+")

    private val ADAPTER_VENDORS = setOf(0x0bda, 0x0b95, 0x0fe6)
    private val CHIPS = mapOf(
        "0bda:8152" to "Realtek RTL8152",
        "0bda:8153" to "Realtek RTL8153B",
        "0fe6:9700" to "CoreChips SR9700",
    )

    fun hasEthernetAdapter(context: Context): Boolean {
        val iface = hasNetworkInterface()
        val usb = usbAdapter(context)
        Log.i(TAG, "adapter check: interface=$iface usb=${usb?.id} ready=${ethernetReady()}")
        return iface || usb != null
    }

    fun usbAdapter(context: Context): Adapter? =
        runCatching { context.getSystemService(UsbManager::class.java)?.deviceList?.values?.firstOrNull { it.vendorId in ADAPTER_VENDORS } }
            .getOrNull()
            ?.let { device ->
                val id = "%04x:%04x".format(device.vendorId, device.productId)
                Adapter(id, CHIPS[id] ?: device.productName ?: "unknown")
            }

    fun hasNetworkInterface(): Boolean = allInterfaces().any { WIRED.matches(it.name) }

    fun ethernetReady(): Boolean = wiredAddress() != null

    fun wiredAddress(): String? = wiredInterfaces()
        .flatMap { it.interfaceAddresses }
        .map { it.address }
        .firstOrNull { it is Inet4Address }
        ?.hostAddress

    fun wiredInterfaces(): List<NetworkInterface> =
        allInterfaces().filter { WIRED.matches(it.name) && runCatching { it.isUp }.getOrDefault(false) }

    private fun allInterfaces(): List<NetworkInterface> =
        runCatching { NetworkInterface.getNetworkInterfaces()?.toList().orEmpty() }.getOrDefault(emptyList())

    fun canControl(context: Context): Boolean = Settings.System.canWrite(context)

    fun start(context: Context, timeoutMs: Long = 6000): String? {
        if (!canControl(context)) return "no permission"
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) HiddenApiBypass.addHiddenApiExemptions("L")
            val tm = context.getSystemService("tethering") ?: return "no tethering service"
            val cbClass = Class.forName("android.net.TetheringManager\$StartTetheringCallback")
            val done = CountDownLatch(1)
            var error: String? = null
            val callback = Proxy.newProxyInstance(cbClass.classLoader, arrayOf(cbClass)) { proxy, method, args ->
                when (method.name) {
                    "onTetheringStarted" -> { done.countDown(); null }
                    "onTetheringFailed" -> { error = "tethering failed (code ${args?.getOrNull(0)})"; done.countDown(); null }
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.getOrNull(0)
                    "toString" -> "CamViewTetherCallback"
                    else -> null
                }
            }
            val method = tm.javaClass.getMethod(
                "startTethering", Int::class.javaPrimitiveType, java.util.concurrent.Executor::class.java, cbClass,
            )
            method.invoke(tm, TETHERING_ETHERNET, context.mainExecutor, callback)
            if (!done.await(timeoutMs, TimeUnit.MILLISECONDS)) return "no answer from tethering service"
            error
        } catch (e: Throwable) {
            Log.w(TAG, "startTethering failed", e)
            (e.cause ?: e).toString()
        }
    }

    fun awaitAddress(timeoutMs: Long = 6000): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (ethernetReady()) return true
            Thread.sleep(250)
        }
        return false
    }
}
