package com.probers.debug.svd

import com.probers.debug.model.SvdAccess
import com.probers.debug.model.SvdReadAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.xml.sax.SAXParseException

class SvdParserTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun resolvesForwardPeripheralInheritanceAndRecomputesOffsetsAndDefaults() {
        val xml = """
            <device><name>STM32</name><size>32</size><resetValue>0xFFFFFFFF</resetValue><peripherals>
              <peripheral derivedFrom="GPIOA"><name>GPIOB</name><baseAddress>0x40020400</baseAddress>
                <access>read-only</access></peripheral>
              <peripheral><name>GPIOA</name><groupName>GPIO</groupName><baseAddress>0x40020000</baseAddress>
                <registers><register><name>STATUS</name><addressOffset>#1000</addressOffset>
                  <fields><field><name>HALF</name><lsb>0</lsb><msb>1</msb><readAction>clear</readAction></field>
                    <field><name>MODE</name><bitRange>[5:4]</bitRange><access>read-only</access>
                      <enumeratedValues><enumeratedValue><name>On</name><value>0b10</value>
                        <description>enabled</description></enumeratedValue></enumeratedValues></field>
                    <field><name>PIN</name><bitOffset>0x1f</bitOffset><bitWidth>1</bitWidth></field>
                  </fields></register></registers>
              </peripheral>
            </peripherals></device>
        """.trimIndent()
        val file = temp.newFile("gpio.svd").apply { writeText(xml) }
        val device = SvdParser.parse(file)
        assertEquals(device, SvdParser.parse(xml))
        val (gpioB, gpioA) = device.peripherals
        val status = gpioB.registers.single()
        assertEquals("GPIOA", gpioB.derivedFrom)
        assertEquals("GPIO", gpioB.groupName)
        assertEquals(0x40020408L, gpioB.absoluteAddress(status))
        assertEquals(SvdAccess.READ_ONLY, status.access)
        assertEquals(SvdAccess.READ_WRITE, gpioA.registers.single().access)
        assertEquals(0xffffffffL, status.resetValue)
        assertEquals(SvdReadAction.CLEAR, status.readAction)
        assertTrue(status.hasReadSideEffects)
        assertEquals(listOf("[1:0]", "[5:4]", "[31]"), status.fields.map { it.bitRangeLabel })
        assertEquals(SvdAccess.READ_ONLY, status.fields[1].access)
        assertEquals("On", status.fields[1].decodeEnum(0x20)?.name)
    }

    @Test
    fun flattensNestedClusterAndRegisterArraysWithStridesAndIndexLabels() {
        val device = SvdParser.parse("""
            <device><name>D</name><peripherals><peripheral><name>TIM</name><baseAddress>0</baseAddress>
              <registers><cluster><dim>2</dim><dimIncrement>0x20</dimIncrement><dimIndex>A-B</dimIndex>
                <name>BANK%s</name><addressOffset>64</addressOffset><size>16</size>
                <cluster><name>CH</name><addressOffset>8</addressOffset>
                  <register><dim>2</dim><dimIncrement>2</dimIncrement><dimIndex>IN,OUT</dimIndex>
                    <name>DATA_%s</name><displayName>Data %s</displayName><addressOffset>0</addressOffset>
                    <readAction>modifyExternal</readAction></register>
                </cluster>
              </cluster></registers>
            </peripheral></peripherals></device>
        """.trimIndent())
        val regs = device.peripherals.single().registers
        assertEquals(listOf("BANKA_CH_DATA_IN", "BANKA_CH_DATA_OUT", "BANKB_CH_DATA_IN", "BANKB_CH_DATA_OUT"), regs.map { it.name })
        assertEquals(listOf(72L, 74L, 104L, 106L), regs.map { it.addressOffset })
        assertEquals("Data OUT", regs.last().displayName)
        assertTrue(regs.all { it.sizeBits == 16 && it.readAction == SvdReadAction.MODIFY_EXTERNAL })
    }

    @Test(expected = IllegalArgumentException::class)
    fun detectsPeripheralInheritanceCycle() {
        SvdParser.parse("""
            <device><name>D</name><peripherals>
            <peripheral derivedFrom="B"><name>A</name></peripheral>
            <peripheral derivedFrom="A"><name>B</name></peripheral>
            </peripherals></device>
        """.trimIndent())
    }

    @Test(expected = SAXParseException::class)
    fun rejectsDocumentsWithADoctype() {
        SvdParser.parse("""<!DOCTYPE device><device><name>D</name><peripherals/></device>""")
    }
}
