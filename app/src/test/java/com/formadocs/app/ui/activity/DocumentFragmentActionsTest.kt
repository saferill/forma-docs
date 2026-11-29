package com.formadocs.app.ui.activity

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DocumentFragmentActionsTest {

    @Test
    fun supportsWebViewActions_disabledForNativeFastPdf() {
        assertFalse(DocumentFragment.supportsWebViewActions("/data/cache/large.pdf"))
    }

    @Test
    fun supportsWebViewActions_enabledForWebViewDocuments() {
        assertTrue(DocumentFragment.supportsWebViewActions(null))
    }
}
