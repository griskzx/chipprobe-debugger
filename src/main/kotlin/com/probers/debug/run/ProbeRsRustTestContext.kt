package com.probers.debug.run

import com.intellij.psi.PsiElement
import org.rust.lang.core.psi.RsFunction
import org.rust.lang.core.psi.ext.RsDocAndAttributeOwner
import org.rust.lang.core.psi.ext.containingCrate
import org.rust.lang.core.psi.ext.isBench
import org.rust.lang.core.psi.ext.isTest
import org.rust.lang.core.psi.ext.isUnderCfgTest
import org.rust.lang.doc.psi.RsDocCodeFence

class ProbeRsRustTestContext : ProbeRsTestContext {
    override fun isTest(element: PsiElement): Boolean {
        val crate by lazy { element.containingCrate }
        return generateSequence(element) { it.parent }.any { item ->
            item is RsDocCodeFence || item is RsFunction && (item.isTest || item.isBench) ||
                item is RsDocAndAttributeOwner && item.isUnderCfgTest(crate)
        }
    }
}
