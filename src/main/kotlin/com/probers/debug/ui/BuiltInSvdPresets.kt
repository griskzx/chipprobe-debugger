package com.probers.debug.ui

object BuiltInSvdPresets {
    /**
     * Architecture-generic ARM Cortex-M System Control Space (SCB, SysTick, DWT) valid across Cortex-M3/M4/M7/M33.
     */
    val CORTEX_M_CORE_ONLY_SVD: String = """
        <device schemaVersion="1.1">
          <name>ARM_CortexM_Core_Preset</name>
          <description>ARM Cortex-M System Control Block, SysTick &amp; DWT</description>
          <width>32</width>
          <size>32</size>
          <access>read-write</access>
          <peripherals>
            <peripheral>
              <name>SCB</name>
              <groupName>Cortex-M</groupName>
              <description>System Control Block</description>
              <baseAddress>0xE000ED00</baseAddress>
              <registers>
                <register><name>CPUID</name><addressOffset>0x00</addressOffset><access>read-only</access></register>
                <register><name>ICSR</name><addressOffset>0x04</addressOffset></register>
                <register><name>VTOR</name><addressOffset>0x08</addressOffset></register>
                <register><name>CCR</name><addressOffset>0x14</addressOffset></register>
                <register><name>CFSR</name><addressOffset>0x28</addressOffset></register>
                <register><name>HFSR</name><addressOffset>0x2C</addressOffset></register>
                <register><name>MMFAR</name><addressOffset>0x34</addressOffset></register>
                <register><name>BFAR</name><addressOffset>0x38</addressOffset></register>
              </registers>
            </peripheral>
            <peripheral>
              <name>SYST</name>
              <groupName>Cortex-M</groupName>
              <description>SysTick Timer</description>
              <baseAddress>0xE000E010</baseAddress>
              <registers>
                <register><name>CSR</name><addressOffset>0x00</addressOffset></register>
                <register><name>RVR</name><addressOffset>0x04</addressOffset></register>
                <register><name>CVR</name><addressOffset>0x08</addressOffset></register>
              </registers>
            </peripheral>
            <peripheral>
              <name>DWT</name>
              <groupName>Cortex-M</groupName>
              <description>Data Watchpoint and Trace Unit</description>
              <baseAddress>0xE0001000</baseAddress>
              <registers>
                <register><name>CTRL</name><addressOffset>0x00</addressOffset></register>
                <register><name>CYCCNT</name><addressOffset>0x04</addressOffset></register>
              </registers>
            </peripheral>
          </peripherals>
        </device>
    """.trimIndent()

    /**
     * Built-in CMSIS-SVD preset covering ARM Cortex-M4 System Control Block (SCB),
     * SysTick, DWT cycle counter, and STM32F4 RCC + GPIOA/GPIOB/GPIOC (including NUCLEO-F439ZI LEDs PB0/PB7/PB14 & Button PC13).
     */
    val STM32F4_CORTEX_M4_SVD: String = """
        <device schemaVersion="1.1" xmlns:xs="http://www.w3.org/2001/XMLSchema-instance">
          <name>STM32F4xx_CortexM4_Preset</name>
          <description>Built-in Cortex-M4 Core &amp; STM32F4 GPIO/RCC Quick Preset</description>
          <width>32</width>
          <size>32</size>
          <access>read-write</access>
          <peripherals>
            <peripheral>
              <name>SCB</name>
              <groupName>Cortex-M4</groupName>
              <description>System Control Block</description>
              <baseAddress>0xE000ED00</baseAddress>
              <registers>
                <register>
                  <name>CPUID</name>
                  <description>CPUID Base Register</description>
                  <addressOffset>0x00</addressOffset>
                  <access>read-only</access>
                  <fields>
                    <field><name>REVISION</name><bitOffset>0</bitOffset><bitWidth>4</bitWidth></field>
                    <field><name>PARTNO</name><bitOffset>4</bitOffset><bitWidth>12</bitWidth></field>
                    <field><name>IMPLEMENTER</name><bitOffset>24</bitOffset><bitWidth>8</bitWidth></field>
                  </fields>
                </register>
                <register>
                  <name>ICSR</name>
                  <description>Interrupt Control and State Register</description>
                  <addressOffset>0x04</addressOffset>
                  <fields>
                    <field><name>VECTACTIVE</name><bitOffset>0</bitOffset><bitWidth>9</bitWidth></field>
                    <field><name>VECTPENDING</name><bitOffset>12</bitOffset><bitWidth>9</bitWidth></field>
                    <field><name>PENDSTSET</name><bitOffset>26</bitOffset><bitWidth>1</bitWidth></field>
                    <field><name>PENDSVSET</name><bitOffset>28</bitOffset><bitWidth>1</bitWidth></field>
                    <field><name>NMIPENDSET</name><bitOffset>31</bitOffset><bitWidth>1</bitWidth></field>
                  </fields>
                </register>
                <register>
                  <name>VTOR</name>
                  <description>Vector Table Offset Register</description>
                  <addressOffset>0x08</addressOffset>
                </register>
                <register>
                  <name>CCR</name>
                  <description>Configuration and Control Register</description>
                  <addressOffset>0x14</addressOffset>
                  <fields>
                    <field><name>UNALIGN_TRP</name><bitOffset>3</bitOffset><bitWidth>1</bitWidth></field>
                    <field><name>DIV_0_TRP</name><bitOffset>4</bitOffset><bitWidth>1</bitWidth></field>
                    <field><name>STKALIGN</name><bitOffset>9</bitOffset><bitWidth>1</bitWidth></field>
                  </fields>
                </register>
                <register>
                  <name>CFSR</name>
                  <description>Configurable Fault Status Register</description>
                  <addressOffset>0x28</addressOffset>
                </register>
                <register>
                  <name>HFSR</name>
                  <description>HardFault Status Register</description>
                  <addressOffset>0x2C</addressOffset>
                </register>
                <register>
                  <name>MMFAR</name>
                  <description>MemManage Fault Address Register</description>
                  <addressOffset>0x34</addressOffset>
                </register>
                <register>
                  <name>BFAR</name>
                  <description>BusFault Address Register</description>
                  <addressOffset>0x38</addressOffset>
                </register>
              </registers>
            </peripheral>
            <peripheral>
              <name>SYST</name>
              <groupName>Cortex-M4</groupName>
              <description>SysTick Timer</description>
              <baseAddress>0xE000E010</baseAddress>
              <registers>
                <register>
                  <name>CSR</name>
                  <description>SysTick Control and Status Register</description>
                  <addressOffset>0x00</addressOffset>
                  <fields>
                    <field><name>ENABLE</name><bitOffset>0</bitOffset><bitWidth>1</bitWidth></field>
                    <field><name>TICKINT</name><bitOffset>1</bitOffset><bitWidth>1</bitWidth></field>
                    <field><name>CLKSOURCE</name><bitOffset>2</bitOffset><bitWidth>1</bitWidth></field>
                    <field><name>COUNTFLAG</name><bitOffset>16</bitOffset><bitWidth>1</bitWidth></field>
                  </fields>
                </register>
                <register><name>RVR</name><description>Reload Value Register</description><addressOffset>0x04</addressOffset></register>
                <register><name>CVR</name><description>Current Value Register</description><addressOffset>0x08</addressOffset></register>
              </registers>
            </peripheral>
            <peripheral>
              <name>DWT</name>
              <groupName>Cortex-M4</groupName>
              <description>Data Watchpoint and Trace Unit</description>
              <baseAddress>0xE0001000</baseAddress>
              <registers>
                <register>
                  <name>CTRL</name>
                  <description>Control Register</description>
                  <addressOffset>0x00</addressOffset>
                  <fields>
                    <field><name>CYCCNTENA</name><bitOffset>0</bitOffset><bitWidth>1</bitWidth></field>
                    <field><name>NUMCOMP</name><bitOffset>28</bitOffset><bitWidth>4</bitWidth></field>
                  </fields>
                </register>
                <register><name>CYCCNT</name><description>Cycle Count Register</description><addressOffset>0x04</addressOffset></register>
              </registers>
            </peripheral>
            <peripheral>
              <name>RCC</name>
              <groupName>STM32F4</groupName>
              <description>Reset and Clock Control</description>
              <baseAddress>0x40023800</baseAddress>
              <registers>
                <register>
                  <name>CR</name>
                  <description>Clock Control Register</description>
                  <addressOffset>0x00</addressOffset>
                  <fields>
                    <field><name>HSION</name><bitOffset>0</bitOffset><bitWidth>1</bitWidth></field>
                    <field><name>HSIRDY</name><bitOffset>1</bitOffset><bitWidth>1</bitWidth></field>
                    <field><name>HSEON</name><bitOffset>16</bitOffset><bitWidth>1</bitWidth></field>
                    <field><name>HSERDY</name><bitOffset>17</bitOffset><bitWidth>1</bitWidth></field>
                    <field><name>PLLON</name><bitOffset>24</bitOffset><bitWidth>1</bitWidth></field>
                    <field><name>PLLRDY</name><bitOffset>25</bitOffset><bitWidth>1</bitWidth></field>
                  </fields>
                </register>
                <register>
                  <name>AHB1ENR</name>
                  <description>AHB1 Peripheral Clock Enable Register</description>
                  <addressOffset>0x30</addressOffset>
                  <fields>
                    <field><name>GPIOAEN</name><bitOffset>0</bitOffset><bitWidth>1</bitWidth></field>
                    <field><name>GPIOBEN</name><bitOffset>1</bitOffset><bitWidth>1</bitWidth></field>
                    <field><name>GPIOCEN</name><bitOffset>2</bitOffset><bitWidth>1</bitWidth></field>
                    <field><name>GPIODEN</name><bitOffset>3</bitOffset><bitWidth>1</bitWidth></field>
                    <field><name>DMA1EN</name><bitOffset>21</bitOffset><bitWidth>1</bitWidth></field>
                    <field><name>DMA2EN</name><bitOffset>22</bitOffset><bitWidth>1</bitWidth></field>
                  </fields>
                </register>
              </registers>
            </peripheral>
            <peripheral>
              <name>GPIOB</name>
              <groupName>GPIO</groupName>
              <description>General-purpose I/Os Port B (NUCLEO LD1=PB0, LD2=PB7, LD3=PB14)</description>
              <baseAddress>0x40020400</baseAddress>
              <registers>
                <register>
                  <name>MODER</name>
                  <description>GPIO port mode register (00=In, 01=Out, 10=AF, 11=Analog)</description>
                  <addressOffset>0x00</addressOffset>
                  <fields>
                    <field><name>MODER0</name><bitOffset>0</bitOffset><bitWidth>2</bitWidth></field>
                    <field><name>MODER7</name><bitOffset>14</bitOffset><bitWidth>2</bitWidth></field>
                    <field><name>MODER14</name><bitOffset>28</bitOffset><bitWidth>2</bitWidth></field>
                  </fields>
                </register>
                <register>
                  <name>IDR</name>
                  <description>GPIO port input data register</description>
                  <addressOffset>0x10</addressOffset>
                  <access>read-only</access>
                  <fields>
                    <field><name>IDR0</name><bitOffset>0</bitOffset><bitWidth>1</bitWidth></field>
                    <field><name>IDR7</name><bitOffset>7</bitOffset><bitWidth>1</bitWidth></field>
                    <field><name>IDR14</name><bitOffset>14</bitOffset><bitWidth>1</bitWidth></field>
                  </fields>
                </register>
                <register>
                  <name>ODR</name>
                  <description>GPIO port output data register (PB0=Green, PB7=Blue, PB14=Red)</description>
                  <addressOffset>0x14</addressOffset>
                  <fields>
                    <field>
                      <name>ODR0_LD1_GREEN</name>
                      <description>Nucleo Green User LED (LD1)</description>
                      <bitOffset>0</bitOffset><bitWidth>1</bitWidth>
                      <enumeratedValues>
                        <enumeratedValue><name>LOW_OFF</name><value>0</value><description>LED Off</description></enumeratedValue>
                        <enumeratedValue><name>HIGH_ON</name><value>1</value><description>LED On</description></enumeratedValue>
                      </enumeratedValues>
                    </field>
                    <field>
                      <name>ODR7_LD2_BLUE</name>
                      <description>Nucleo Blue User LED (LD2)</description>
                      <bitOffset>7</bitOffset><bitWidth>1</bitWidth>
                      <enumeratedValues>
                        <enumeratedValue><name>LOW_OFF</name><value>0</value><description>LED Off</description></enumeratedValue>
                        <enumeratedValue><name>HIGH_ON</name><value>1</value><description>LED On</description></enumeratedValue>
                      </enumeratedValues>
                    </field>
                    <field>
                      <name>ODR14_LD3_RED</name>
                      <description>Nucleo Red User LED (LD3)</description>
                      <bitOffset>14</bitOffset><bitWidth>1</bitWidth>
                      <enumeratedValues>
                        <enumeratedValue><name>LOW_OFF</name><value>0</value><description>LED Off</description></enumeratedValue>
                        <enumeratedValue><name>HIGH_ON</name><value>1</value><description>LED On</description></enumeratedValue>
                      </enumeratedValues>
                    </field>
                  </fields>
                </register>
              </registers>
            </peripheral>
            <peripheral derivedFrom="GPIOB">
              <name>GPIOA</name>
              <description>General-purpose I/Os Port A</description>
              <baseAddress>0x40020000</baseAddress>
            </peripheral>
            <peripheral derivedFrom="GPIOB">
              <name>GPIOC</name>
              <description>General-purpose I/Os Port C (PC13=User Button B1)</description>
              <baseAddress>0x40020800</baseAddress>
            </peripheral>
          </peripherals>
        </device>
    """.trimIndent()
}
