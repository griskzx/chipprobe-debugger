package com.probers.debug.icons

import com.intellij.openapi.util.IconLoader
import javax.swing.Icon

object ProbeIcons {
    @JvmField val ToolWindow: Icon = icon("toolWindow")
    @JvmField val Mcu: Icon = icon("mcu")
    @JvmField val UsbProbe: Icon = icon("usbProbe")
    @JvmField val Flash: Icon = icon("flash")
    @JvmField val HardwareReset: Icon = icon("hardwareReset")
    @JvmField val ChipErase: Icon = icon("chipErase")
    @JvmField val RttTerminal: Icon = icon("rttTerminal")
    @JvmField val RegisterBitfield: Icon = icon("registerBitfield")
    @JvmField val MemoryMatrix: Icon = icon("memoryMatrix")
    @JvmField val FaultDiagnosis: Icon = icon("faultDiagnosis")

    private fun icon(name: String): Icon = IconLoader.getIcon("/icons/$name.svg", ProbeIcons::class.java)
}
