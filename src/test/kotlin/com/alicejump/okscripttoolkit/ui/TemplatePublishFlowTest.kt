package com.alicejump.okscripttoolkit.ui

import com.alicejump.okscripttoolkit.TestTmp
import com.alicejump.okscripttoolkit.core.TemplateExportFormat
import com.alicejump.okscripttoolkit.core.TemplatePublishPolicy
import com.alicejump.okscripttoolkit.core.WindowConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

class TemplatePublishFlowTest {
    @Test fun `resuming after a project root change discards the old enum path and confirmations`() {
        val root = TestTmp.create("publish-original-root").toPath()
        val otherRoot = TestTmp.create("publish-changed-root").toPath()
        val plan = TemplatePublishPlan(root, "assets", root.resolve("labels.py").toString(), TemplateExportFormat.PACKED,
            setOf(TemplatePublishPolicy.PackedWarning.UnknownConfig))
        assertSame(plan, plan.reuseFor(root.resolve(".")))
        assertNull(plan.reuseFor(otherRoot), "cross-root paths must not reach relativize or reuse a prior warning acknowledgement")
    }

    @Test fun `final validation checks the project root both before and after probing configuration`() {
        val root = TestTmp.create("publish-root-probe").toPath()
        val otherRoot = TestTmp.create("publish-root-probe-changed").toPath()
        val plan = TemplatePublishPlan(root, "assets", null, TemplateExportFormat.SPLIT)
        var reads = 0
        assertEquals(TemplatePublishPolicy.Validation.ProjectChanged,
            plan.validateBeforeWrite({ otherRoot }, { reads++; WindowConfig() }))
        assertEquals(0, reads, "an old root must not even be probed after the project changes")
        var currentRoot = root
        assertEquals(TemplatePublishPolicy.Validation.ProjectChanged,
            plan.validateBeforeWrite({ currentRoot }, { currentRoot = otherRoot; reads++; WindowConfig() }))
        assertEquals(1, reads)
        assertEquals(TemplatePublishPolicy.Validation.Ready,
            plan.validateBeforeWrite({ root }, { WindowConfig() }))
    }

    @Test fun `rename checks scan project imports and exclude dependency copies`() {
        val root = TestTmp.create("ok-enum-refs").toPath()
        fun write(file: String, text: String) {
            val target = root.resolve(file)
            java.nio.file.Files.createDirectories(target.parent)
            java.nio.file.Files.writeString(target, text)
        }
        write("src/task.py", "from src.labels import OldLabels as fL")
        write("src/unrelated.py", "from src.labels import OtherLabels")
        write(".venv/lib/dependency.py", "from src.labels import OldLabels")
        write("node_modules/sample.py", "from src.labels import OldLabels")
        assertEquals(listOf("src/task.py"), scanEnumReferences(root, "OldLabels"))
        assertEquals(emptyList(), scanEnumReferences(root, ""))
    }
}
