package com.pavliha.camview

import android.content.Context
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
    private const val TAG = "CamView"
    private const val TETHERING_ETHERNET = 5
    private val WIRED = Regex("^(eth|usb|rndis)\\d+")

    private val ADAPTER_VENDORS = setOf(0x0bda, 0x0b95, 0x0fe6)

    fun hasEthernetAdapter(context: Context): Boolean {
        val iface = runCatching { NetworkInterface.getNetworkInterfaces()?.toList().orEmpty() }
            .getOrDefault(emptyList()).any { WIRED.matches(it.name) }
        val usb = runCatching {
            context.getSystemService(android.hardware.usb.UsbManager::class.java)?.deviceList?.values
                ?.any { it.vendorId in ADAPTER_VENDORS } ?: false
        }.getOrDefault(false)
        Log.i(TAG, "adapter check: interface=$iface usb=$usb ready=${ethernetReady()}")
        return iface || usb
    }

    fun ethernetReady(): Boolean = wiredAddress() != null

    fun wiredAddress(): String? = wiredInterfaces()
        .flatMap { it.interfaceAddresses }
        .map { it.address }
        .firstOrNull { it is Inet4Address }
        ?.hostAddress

    fun wiredInterfaces(): List<NetworkInterface> =
        runCatching { NetworkInterface.getNetworkInterfaces()?.toList().orEmpty() }.getOrDefault(emptyList())
            .filter { WIRED.matches(it.name) && runCatching { it.isUp }.getOrDefault(false) }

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
            error ?: waitForAddress(timeoutMs)
        } catch (e: Throwable) {
            Log.w(TAG, "startTethering failed", e)
            (e.cause ?: e).toString()
        }
    }

    private fun waitForAddress(timeoutMs: Long): String? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (ethernetReady()) return null
            Thread.sleep(250)
        }
        return "tethering on, but the adapter got no address"
    }
}
