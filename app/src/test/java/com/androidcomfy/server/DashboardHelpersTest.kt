package com.androidcomfy.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DashboardHelpersTest {

    @Test
    fun parseComputeDevicesParsesTabSeparatedOutput() {
        val devices = parseComputeDevices(
            "Vulkan0\tImmortalis-G925\nCPU\tARM64\n",
        )
        assertEquals(2, devices.size)
        assertEquals(ComputeDevice("Vulkan0", "Immortalis-G925"), devices[0])
        assertEquals(ComputeDevice("CPU", "ARM64"), devices[1])
    }

    @Test
    fun resolveBackendSpecHonorsExplicitPreferredDevice() {
        val devices = "Vulkan0\tImmortalis-G925\nVulkan1\tMock\nCPU\tARM64"
        assertEquals(
            "all=Vulkan1,te=cpu",
            resolveBackendSpec(SdModelConfig(preferredDevice = "Vulkan1", clipOnCpu = true), devices),
        )
        assertEquals(
            "Vulkan1",
            resolveBackendSpec(SdModelConfig(preferredDevice = "Vulkan1", clipOnCpu = false), devices),
        )
        assertEquals(
            "cpu",
            resolveBackendSpec(SdModelConfig(preferredDevice = "cpu", clipOnCpu = true), devices),
        )
    }

    @Test
    fun classifyIpv4DistinguishesLanTailscaleAndFiltersLoopback() {
        assertNull(classifyIpv4("127.0.0.1", "lo", 8188))
        assertNull(classifyIpv4("169.254.12.3", "wlan0", 8188))

        val lan = classifyIpv4("192.168.1.42", "wlan0", 8188)!!
        assertFalse(lan.isTailscale)
        assertEquals("LAN (wlan0)", lan.label)
        assertEquals("http://192.168.1.42:8188", lan.url)

        val tsLow = classifyIpv4("100.64.0.1", "tun0", 8188)!!
        assertTrue(tsLow.isTailscale)
        assertEquals("Tailscale", tsLow.label)

        val tsHigh = classifyIpv4("100.127.255.254", "tun0", 8188)!!
        assertTrue(tsHigh.isTailscale)

        val notTs = classifyIpv4("100.63.0.1", "eth0", 8188)!!
        assertFalse(notTs.isTailscale)
        assertEquals("IP (eth0)", notTs.label)
    }
}
