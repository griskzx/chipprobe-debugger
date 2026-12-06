package com.probers.debug.svd

import com.probers.debug.model.SvdAccess
import com.probers.debug.model.SvdDevice
import com.probers.debug.model.SvdEnumeratedValue
import com.probers.debug.model.SvdField
import com.probers.debug.model.SvdPeripheral
import com.probers.debug.model.SvdReadAction
import com.probers.debug.model.SvdRegister
import org.w3c.dom.Element
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.io.File
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

object SvdParser {
    fun parse(xmlContent: String): SvdDevice = parse(InputSource(xmlContent.reader()))

    fun parse(file: File): SvdDevice = file.inputStream().use { parse(InputSource(it)) }

    private fun parse(source: InputSource): SvdDevice {
        val factory = DocumentBuilderFactory.newDefaultInstance().apply {
            isNamespaceAware = true
            isXIncludeAware = false
            isExpandEntityReferences = false
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
            setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
        }
        val device = factory.newDocumentBuilder().apply { setErrorHandler(DefaultHandler()) }
            .parse(source).documentElement
        require(device.localName == "device") { "Expected CMSIS-SVD device root" }
        val nodes = device.child("peripherals")?.children("peripheral").orEmpty().toList()
        val byName = nodes.associateBy { it.required("name") }
        val defaults = RegisterProperties().withOverrides(device)
        val budget = ExpansionBudget()
        val peripherals = nodes.map { parsePeripheral(it, byName, defaults, budget) }
        return SvdDevice(device.required("name"), device.value("description").orEmpty(), peripherals)
    }

    private fun parsePeripheral(
        node: Element, byName: Map<String, Element>, defaults: RegisterProperties, budget: ExpansionBudget
    ): SvdPeripheral {
        val hierarchy = mutableListOf<Element>()
        val visited = mutableSetOf<Element>()
        var current = node
        while (true) {
            require(visited.add(current)) { "Cyclic peripheral inheritance at ${current.required("name")}" }
            hierarchy.add(current)
            val parent = current.getAttribute("derivedFrom")
            if (parent.isBlank()) break
            current = requireNotNull(byName[parent]) { "Unknown base peripheral '$parent'" }
        }
        val lineage = hierarchy.asReversed()
        val properties = lineage.fold(defaults) { inherited, element -> inherited.withOverrides(element) }
        val registers = linkedMapOf<String, SvdRegister>()
        for (ancestor in lineage) {
            ancestor.child("registers")?.let { flatten(it, "", 0L, properties, registers, budget) }
        }
        return SvdPeripheral(
            name = node.required("name"),
            description = hierarchy.firstNotNullOfOrNull { it.value("description") }.orEmpty(),
            groupName = hierarchy.firstNotNullOfOrNull { it.value("groupName") },
            derivedFrom = node.getAttribute("derivedFrom").ifBlank { null },
            baseAddress = requireNotNull(hierarchy.firstNotNullOfOrNull { it.number("baseAddress") }) {
                "Missing baseAddress for ${node.required("name")}"
            },
            registers = registers.values.toList()
        )
    }

    private data class RegisterProperties(
        val size: Int = 32,
        val access: SvdAccess = SvdAccess.READ_WRITE,
        val reset: Long? = null
    ) {
        fun withOverrides(node: Element) = RegisterProperties(
            node.number("size")?.let(Math::toIntExact) ?: size,
            node.access() ?: access,
            node.number("resetValue") ?: reset
        )
    }

    // DOM limits apply to the XML itself. Nested dimensions can expand a tiny document considerably.
    private class ExpansionBudget {
        private var remaining = 1_000_000
        fun consume(count: Int) {
            require(count in 1..remaining) { "Invalid or excessive SVD array expansion ($count)" }
            remaining -= count
        }
    }

    private fun flatten(
        container: Element, prefix: String, base: Long, inherited: RegisterProperties,
        registers: MutableMap<String, SvdRegister>, budget: ExpansionBudget
    ) {
        for (node in container.children()) {
            if (node.localName != "register" && node.localName != "cluster") continue
            val template = node.required("name")
            val offset = Math.addExact(base, node.requiredNumber("addressOffset"))
            val properties = inherited.withOverrides(node)
            val dim = node.number("dim")?.let(Math::toIntExact)
            budget.consume(dim ?: 1)
            val labels = dim?.let { indices(node.value("dimIndex"), it) }
            val stride = if (dim == null) 0L else node.requiredNumber("dimIncrement")
            val displayName = node.value("displayName")
            val description = node.value("description").orEmpty()
            val fields = node.child("fields")?.children("field").orEmpty().toList()
            val fieldModels = fields.map(::parseField)
            val readAction = node.value("readAction")?.let(::readAction) ?: fieldReadAction(fields)
            repeat(dim ?: 1) { index ->
                val label = labels?.get(index) ?: if (dim != null) index.toString() else null
                val name = prefix + expandName(template, label)
                val address = Math.addExact(offset, Math.multiplyExact(index.toLong(), stride))
                if (node.localName == "cluster") {
                    flatten(node, "${name}_", address, properties, registers, budget)
                } else {
                    registers[name] = SvdRegister(
                        name = name,
                        displayName = displayName?.let { expandName(it, label) } ?: name,
                        description = description,
                        addressOffset = address,
                        sizeBits = properties.size,
                        access = properties.access,
                        resetValue = properties.reset,
                        readAction = readAction,
                        fields = fieldModels
                    )
                }
            }
        }
    }

    private fun expandName(template: String, label: String?): String = when {
        label == null -> template
        "%s" in template -> template.replace("%s", label)
        else -> template + label
    }

    private val indexRange = Regex("""(\d+)-([0-9]+)|([a-zA-Z])-([a-zA-Z])""")

    private fun indices(value: String?, count: Int): List<String>? {
        if (value == null) return null
        val range = indexRange.matchEntire(value)
        val labels = when {
            range == null -> value.split(',').map(String::trim)
            range.groupValues[1].isNotEmpty() -> {
                val start = range.groupValues[1].toLong()
                val end = range.groupValues[2].toLong()
                require(end - start == count - 1L) { "dimIndex '$value' disagrees with dim $count" }
                List(count) { (start + it).toString() }
            }
            else -> (range.groupValues[3].single()..range.groupValues[4].single()).map { it.toString() }
        }
        require(labels.size == count) { "dimIndex '$value' disagrees with dim $count" }
        return labels
    }

    private fun parseField(node: Element): SvdField {
        val range = node.value("bitRange")?.removeSurrounding("[", "]")?.split(':')
        val low = node.number("bitOffset") ?: node.number("lsb") ?: range?.last()?.let(::parseNumber)
        val offset = Math.toIntExact(requireNotNull(low) { "Missing bit offset for ${node.required("name")}" })
        val high = node.number("msb") ?: range?.first()?.let(::parseNumber)
        val width = node.number("bitWidth") ?: high?.let { it - offset + 1 } ?: 1L
        require(offset in 0..63 && width in 1L..(64L - offset)) { "Invalid field range at ${node.required("name")}" }
        val values = node.children("enumeratedValues").flatMap { it.children("enumeratedValue") }.mapNotNull { entry ->
            val raw = entry.value("value") ?: return@mapNotNull null // isDefault entries have no fixed value.
            if (raw.startsWith('#') && raw.contains('x', ignoreCase = true)) return@mapNotNull null
            SvdEnumeratedValue(entry.required("name"), parseNumber(raw), entry.value("description").orEmpty())
        }.toList()
        return SvdField(node.required("name"), node.value("description").orEmpty(), offset, width.toInt(), node.access(), values)
    }

    private fun fieldReadAction(fields: List<Element>): SvdReadAction {
        val actions = fields.mapNotNull { it.value("readAction")?.let(::readAction) }.distinct()
        return when (actions.size) {
            0 -> SvdReadAction.NONE
            1 -> actions.single()
            else -> SvdReadAction.MODIFY
        }
    }

    private fun readAction(value: String): SvdReadAction = when (value) {
        "clear" -> SvdReadAction.CLEAR
        "set" -> SvdReadAction.SET
        "modify" -> SvdReadAction.MODIFY
        "modifyExternal" -> SvdReadAction.MODIFY_EXTERNAL
        else -> throw IllegalArgumentException("Unknown SVD readAction '$value'")
    }

    private fun Element.access() = when (val mode = value("access")) {
        null -> null
        "read-only" -> SvdAccess.READ_ONLY
        "write-only" -> SvdAccess.WRITE_ONLY
        "read-write" -> SvdAccess.READ_WRITE
        "writeOnce" -> SvdAccess.WRITE_ONCE
        "read-writeOnce" -> SvdAccess.READ_WRITE_ONCE
        else -> throw IllegalArgumentException("Unknown SVD access '$mode'")
    }

    private fun parseNumber(value: String): Long {
        val digits = value.trim().replace("_", "")
        return when {
            digits.startsWith("0x", true) -> digits.substring(2).toULong(16).toLong()
            digits.startsWith("0b", true) -> digits.substring(2).toULong(2).toLong()
            digits.startsWith('#') -> digits.substring(1).toULong(2).toLong()
            else -> digits.toULong().toLong()
        }
    }

    private fun Element.number(tag: String): Long? = value(tag)?.let(::parseNumber)
    private fun Element.requiredNumber(tag: String): Long = parseNumber(required(tag))
    private fun Element.required(tag: String): String = requireNotNull(value(tag)) { "Missing <$tag> in <$localName>" }
    private fun Element.value(tag: String): String? = child(tag)?.textContent?.trim()
    private fun Element.child(tag: String): Element? = children(tag).firstOrNull()
    private fun Element.children(tag: String? = null): Sequence<Element> =
        generateSequence(firstChild) { it.nextSibling }.filterIsInstance<Element>().filter { tag == null || it.localName == tag }
}
