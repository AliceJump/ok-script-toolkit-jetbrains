package com.alicejump.okscripttoolkit.ui

import com.alicejump.okscripttoolkit.TestTmp
import com.alicejump.okscripttoolkit.core.AnnotationDataChanges
import com.alicejump.okscripttoolkit.core.AnnotationMergeMode
import com.alicejump.okscripttoolkit.core.AnnotationSessionSyncState
import com.alicejump.okscripttoolkit.core.CocoAnnotationData
import com.alicejump.okscripttoolkit.core.CocoAnnotationEdit
import com.alicejump.okscripttoolkit.core.MergeShape
import com.alicejump.okscripttoolkit.core.RuntimeTemplateSources
import com.alicejump.okscripttoolkit.core.acceptAnnotationSave
import com.alicejump.okscripttoolkit.core.reconcileAnnotationSession
import java.awt.image.BufferedImage
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UnifiedAnnotationSessionSaveTest {
    private fun mergeShapes(values: List<UnifiedShape>): List<MergeShape> = values.map {
        MergeShape(it.id, it.name, it.x, it.y, it.w, it.h)
    }

    private fun shapes(data: CocoAnnotationData): List<UnifiedShape> {
        val names = data.categories().associate { it.id to it.name }
        val image = checkNotNull(data.getImageEntryForFile("original.png"))
        return data.getAnnotationsForImage(image.id).map {
            UnifiedShape(it.id, names.getValue(it.categoryId), it.bbox[0], it.bbox[1], it.bbox[2], it.bbox[3])
        }
    }

    @Test
    fun `saved disk ids remain focusable through retained undo and redo snapshots`() {
        val root = TestTmp.create("annotation-session-save").toPath()
        val source = Files.createDirectories(root.resolve("ok_templates"))
        assertTrue(ImageIO.write(BufferedImage(20, 12, BufferedImage.TYPE_INT_RGB), "png", source.resolve("original.png").toFile()))
        val authoring = Files.writeString(source.resolve("coco_annotations.json"), """{
            "images":[{"id":1,"file_name":"original.png","width":20,"height":12}],
            "categories":[{"id":1,"name":"button"}],
            "annotations":[
                {"id":11,"image_id":1,"category_id":1,"bbox":[7,3,4,2]},
                {"id":29,"image_id":1,"category_id":1,"bbox":[2,4,4,4]}
            ]
        }""")
        val split = Files.createDirectories(root.resolve("assets/templates"))
        assertTrue(ImageIO.write(BufferedImage(4, 4, BufferedImage.TYPE_INT_RGB), "png", split.resolve("button_20x12_2_4.png").toFile()))
        val runtime = RuntimeTemplateSources.loadSplit(split, root).getValue("button")
        val data = CocoAnnotationData().also { it.load(root.toString(), "ok_templates") }
        var before = shapes(data)
        var after = before.mapIndexed { index, shape -> if (index == 0) shape.copy(y = 5) else shape }
        var local = after
        var nextId = 30
        var selectedId = before[1].id
        var sync = acceptAnnotationSave(mergeShapes(before), data.revision)

        fun saveAndFocus(): Int {
            assertTrue(data.saveAnnotationEdits(listOf(CocoAnnotationEdit("original.png", 20 to 12,
                local.map { it.name to intArrayOf(it.x, it.y, it.w, it.h) }))))
            val snapshot = data.annotationSnapshot()
            val canonical = templateAnnotationShapes(snapshot.data, "original.png")
            val accepted = acceptTemplateAnnotationSave(sync.copy(local = mergeShapes(local), dirty = true),
                canonical, snapshot.revision, before + after, nextId)
            val remap = assertNotNull(accepted.idRemap, "id-only saves retain undo and redo snapshots")
            sync = accepted.sync
            before = remap.shapes(before)
            after = remap.shapes(after)
            selectedId = remap.id(selectedId)
            nextId = remap.nextId
            local = canonical
            val original = assertNotNull(RuntimeTemplateSources.originalForSplit(runtime, listOf(authoring)))
            val focused = assertNotNull(annotationFocusShape(local, "button", original.annotationId))
            assertEquals(local[1], focused, "disk lookup must focus the second same-name shape in this existing session")
            assertEquals(focused.id, selectedId, "accepting a save preserves the current selection")
            assertEquals(local.map { it.id }, before.map { it.id })
            assertEquals(local.map { it.id }, after.map { it.id })
            assertTrue(nextId > local.maxOf { it.id }, "new local shapes must not reuse an accepted disk id")
            assertEquals(snapshot.revision, sync.revision)
            assertEquals(mergeShapes(canonical), sync.base)
            return focused.id
        }

        val firstSavedId = saveAndFocus()
        assertNotEquals(29, firstSavedId, "the real writer reallocates ids, reproducing the review finding")
        local = before // Undo keeps the transaction and restores its remapped snapshot.
        assertEquals(3, local[0].y)
        val undoSavedId = saveAndFocus()
        assertNotEquals(firstSavedId, undoSavedId)
        local = after // Redo uses the same retained transaction after the undo save.
        assertEquals(5, local[0].y)
        assertNotEquals(undoSavedId, saveAndFocus())
        local = before
        assertEquals(3, local[0].y, "the first edit is still undoable after repeated saved reverse lookups")
        saveAndFocus()
    }

    @Test
    fun `disk id reuse cannot alias a deleted shape retained by undo`() {
        val root = TestTmp.create("annotation-session-save-reused-id").toPath()
        Files.createDirectories(root.resolve("ok_templates"))
        val data = CocoAnnotationData().also { it.load(root.toString(), "ok_templates") }
        val deleted = UnifiedShape(1, "button", 7, 3, 4, 2)
        val added = UnifiedShape(7, "button", 2, 4, 4, 4)
        assertTrue(data.saveAnnotationEdits(listOf(CocoAnnotationEdit("original.png", 20 to 12,
            listOf(added.name to intArrayOf(added.x, added.y, added.w, added.h))))))
        val canonical = shapes(data)
        assertEquals(1, canonical.single().id, "an empty source can reuse a historical local id")
        val remap = annotationSaveIdRemap(listOf(added), canonical, listOf(deleted, added), 8)
        val restored = remap.shapes(listOf(deleted, added))
        assertEquals(canonical.single(), restored[1])
        assertNotEquals(restored[0].id, restored[1].id,
            "undo must restore the deleted shape with an identity distinct from the saved live shape")
        assertTrue(remap.nextId > restored.maxOf { it.id })
        assertEquals(deleted.copy(id = restored[0].id), restored[0], "only ids change in retained history")

        assertTrue(data.saveAnnotationEdits(listOf(CocoAnnotationEdit("original.png", 20 to 12,
            restored.map { it.name to intArrayOf(it.x, it.y, it.w, it.h) }))))
        val restoredCanonical = shapes(data)
        val secondRemap = annotationSaveIdRemap(restored, restoredCanonical, restored, remap.nextId)
        assertEquals(restoredCanonical, secondRemap.shapes(restored))
        assertEquals(restoredCanonical[1], annotationFocusShape(restoredCanonical, "button", restoredCanonical[1].id))
    }

    @Test
    fun `writer snapshot reconciles preserved external edits without accepting a later disk revision`() {
        val root = TestTmp.create("annotation-session-save-external").toPath()
        val source = Files.createDirectories(root.resolve("ok_templates"))
        for (name in listOf("original.png", "other.png")) {
            assertTrue(ImageIO.write(BufferedImage(20, 12, BufferedImage.TYPE_INT_RGB), "png", source.resolve(name).toFile()))
        }
        fun edit(file: String, x: Int, y: Int) = CocoAnnotationEdit(file, 20 to 12,
            listOf(file.substringBefore('.') to intArrayOf(x, y, 4, 4)))
        val open = CocoAnnotationData().also { it.load(root.toString(), "ok_templates") }
        assertTrue(open.saveAnnotationEdits(listOf(edit("original.png", 2, 4), edit("other.png", 7, 3))))
        val before = open.annotationSnapshot()
        val original = templateAnnotationShapes(before.data, "original.png")
        val other = templateAnnotationShapes(before.data, "other.png")
        val edited = original.map { it.copy(x = 3) }
        val dirtySession = AnnotationSessionSyncState(mergeShapes(original), mergeShapes(edited), before.revision, dirty = true)
        val cleanSession = acceptAnnotationSave(mergeShapes(other), before.revision)
        val external = CocoAnnotationData().also { it.load(root.toString(), "ok_templates") }

        // This write happens after the panel's preflight, before its real writer rereads disk.
        assertTrue(external.saveAnnotationEdits(listOf(edit("other.png", 7, 4))))
        assertEquals(before.revision, open.revision)
        val authoring = checkNotNull(open.annotationFile)
        var wroteAfterSave = false
        AnnotationDataChanges.subscribe { changed ->
            if (changed == authoring && !wroteAfterSave) {
                wroteAfterSave = true
                // writeCoco has already set the panel service's content/revision. The
                // second writer changes disk before saveAnnotationEdits returns.
                assertTrue(external.saveAnnotationEdits(listOf(edit("other.png", 7, 6))))
            }
        }.use {
            assertTrue(open.saveAnnotationEdits(listOf(edit("original.png", 3, 4))))
        }
        assertTrue(wroteAfterSave)
        val saved = open.annotationSnapshot()
        val savedOriginal = templateAnnotationShapes(saved.data, "original.png")
        val savedOther = templateAnnotationShapes(saved.data, "other.png")
        assertEquals(4, savedOther.single().y, "the writer preserved the other image's first external update")
        assertNotEquals(saved.revision, Files.readString(authoring), "disk already contains a newer external write")

        val acceptedDirty = acceptTemplateAnnotationSave(dirtySession, savedOriginal, saved.revision, original + edited, 10)
        assertNotNull(acceptedDirty.idRemap, "the actual edited image still keeps its undo history")
        assertFalse(acceptedDirty.sync.dirty)
        assertEquals(mergeShapes(savedOriginal), acceptedDirty.sync.base)

        val acceptedClean = acceptTemplateAnnotationSave(cleanSession, savedOther, saved.revision, other, 10)
        assertNull(acceptedClean.idRemap, "changed content uses external reconciliation and invalidates only this session's history")
        assertFalse(acceptedClean.sync.dirty)
        assertEquals(mergeShapes(savedOther), acceptedClean.sync.local)
        assertEquals(4, acceptedClean.sync.local.single().y)
        assertEquals(saved.revision, acceptedClean.sync.revision, "accept the content's own writer revision, not the newer disk revision")

        open.reload()
        val newest = open.annotationSnapshot()
        assertEquals(4, templateAnnotationShapes(saved.data, "other.png").single().y, "the captured snapshot survives later service reloads")
        assertNotEquals(acceptedClean.sync.revision, newest.revision, "the next external check must still see the later update")
        val reconciled = reconcileAnnotationSession(AnnotationMergeMode.TEMPLATE, acceptedClean.sync,
            mergeShapes(templateAnnotationShapes(newest.data, "other.png")), newest.revision)
        assertFalse(reconciled.dirty)
        assertEquals(6, reconciled.local.single().y)
        assertEquals(newest.revision, reconciled.revision)
    }

    @Test
    fun `clean session keeps history when the writer preserved only external id changes`() {
        val root = TestTmp.create("annotation-session-clean-save-ids").toPath()
        Files.createDirectories(root.resolve("ok_templates"))
        fun edit(file: String) = CocoAnnotationEdit(file, 20 to 12, listOf("button" to intArrayOf(2, 4, 4, 4)))
        val open = CocoAnnotationData().also { it.load(root.toString(), "ok_templates") }
        assertTrue(open.saveAnnotationEdits(listOf(edit("original.png"), edit("other.png"))))
        val before = open.annotationSnapshot()
        val local = templateAnnotationShapes(before.data, "other.png")
        val historyBefore = local.map { it.copy(x = 1) }
        val cleanSession = acceptAnnotationSave(mergeShapes(local), before.revision)
        val external = CocoAnnotationData().also { it.load(root.toString(), "ok_templates") }
        assertTrue(external.saveAnnotationEdits(listOf(edit("other.png"))))
        assertTrue(open.saveAnnotationEdits(listOf(edit("original.png"))))
        val saved = open.annotationSnapshot()
        val canonical = templateAnnotationShapes(saved.data, "other.png")
        assertNotEquals(local.single().id, canonical.single().id)

        val accepted = acceptTemplateAnnotationSave(cleanSession, canonical, saved.revision, historyBefore + local, 10)
        val remap = assertNotNull(accepted.idRemap, "a clean session's id-only change must not clear its history")
        assertFalse(accepted.sync.dirty)
        assertEquals(canonical, remap.shapes(local))
        assertEquals(canonical.single().copy(x = 1), remap.shapes(historyBefore).single(),
            "the retained undo snapshot keeps its geometry while following the canonical identity")
        assertEquals(saved.revision, accepted.sync.revision)
    }

    @Test
    fun `another image save and undo preserve an unfinished drag or resize across disk id changes`() {
        for (gesture in listOf("drag", "resize")) {
            val root = TestTmp.create("annotation-session-preview-$gesture").toPath()
            val folder = Files.createDirectories(root.resolve("ok_templates"))
            for (file in listOf("a.png", "b.png")) {
                assertTrue(ImageIO.write(BufferedImage(20, 12, BufferedImage.TYPE_INT_RGB), "png", folder.resolve(file).toFile()))
            }
            fun edit(file: String, x: Int, y: Int = 3, w: Int = 4, h: Int = 4) =
                CocoAnnotationEdit(file, 20 to 12, listOf(file to intArrayOf(x, y, w, h)))
            val writer = CocoAnnotationData().also { it.load(root.toString(), "ok_templates") }
            assertTrue(writer.saveAnnotationEdits(listOf(edit("a.png", 2), edit("b.png", 7))))
            val initial = writer.annotationSnapshot()
            val committed = templateAnnotationShapes(initial.data, "b.png").single()
            var sync = acceptAnnotationSave(mergeShapes(listOf(committed)), initial.revision)
            var preview = listOf(if (gesture == "drag") committed.copy(x = 9) else committed.copy(w = 6, h = 5))
            var historyBefore = listOf(committed.copy(x = 6))
            var historyAfter = listOf(committed)
            var selectedId = committed.id
            var gestureId = committed.id
            var gestureOriginal = committed
            var nextId = 10
            val external = CocoAnnotationData().also { it.load(root.toString(), "ok_templates") }

            // A changes and is then undone while B's mouse gesture has not been
            // released. An id-only external rewrite makes the remapping observable.
            for (aX in listOf(3, 2)) {
                assertTrue(external.saveAnnotationEdits(listOf(edit("b.png", 7))))
                assertTrue(writer.saveAnnotationEdits(listOf(edit("a.png", aX))))
                val saved = writer.annotationSnapshot()
                val canonical = templateAnnotationShapes(saved.data, "b.png")
                val accepted = acceptTemplateAnnotationSave(sync, canonical, saved.revision,
                    historyBefore + historyAfter, nextId, preview)
                val remap = assertNotNull(accepted.idRemap,
                    "an unfinished $gesture is not an external content change and must not clear history or applySession")
                assertNotEquals(gestureId, canonical.single().id)
                selectedId = remap.id(selectedId)
                gestureId = remap.id(gestureId)
                gestureOriginal = remap.shape(gestureOriginal)
                historyBefore = remap.shapes(historyBefore)
                historyAfter = remap.shapes(historyAfter)
                preview = accepted.shapes
                sync = accepted.sync
                nextId = remap.nextId

                val continued = if (gesture == "drag") gestureOriginal.copy(x = gestureOriginal.x + 2)
                    else gestureOriginal.copy(w = gestureOriginal.w + 2, h = gestureOriginal.h + 1)
                assertEquals(listOf(continued), preview, "the visible preview survives until mouse release")
                assertEquals(preview.single().id, selectedId, "selection follows the persisted id")
                assertEquals(preview.single().id, gestureId, "drag/resize references still point at the preview")
                assertEquals(canonical.single(), gestureOriginal, "the gesture origin remains the committed geometry")
                assertEquals(6, historyBefore.single().x, "earlier undo geometry is preserved")
                assertEquals(canonical, historyAfter)
                assertFalse(sync.dirty, "the still-unreleased preview is not a committed edit")
                assertEquals(mergeShapes(canonical), sync.local)
                assertEquals(mergeShapes(canonical), sync.base)
                assertNotEquals(mergeShapes(preview), sync.local)
                assertEquals(7, templateAnnotationShapes(saved.data, "b.png").single().x)
                assertEquals(4, templateAnnotationShapes(saved.data, "b.png").single().w)
            }

            // Releasing B now commits the surviving gesture as one ordinary edit.
            val released = sync.copy(local = mergeShapes(preview), dirty = true)
            val shape = released.local.single()
            assertTrue(writer.saveAnnotationEdits(listOf(edit("b.png", shape.x, shape.y, shape.w, shape.h))))
            val saved = writer.annotationSnapshot()
            val canonical = templateAnnotationShapes(saved.data, "b.png")
            val accepted = acceptTemplateAnnotationSave(released, canonical, saved.revision,
                listOf(gestureOriginal) + preview, nextId, preview)
            val remap = assertNotNull(accepted.idRemap)
            assertEquals(canonical, accepted.shapes)
            assertEquals(canonical.single().id, remap.id(selectedId))
            val undo = remap.shape(gestureOriginal)
            assertEquals(7, undo.x)
            assertEquals(4, undo.w, "undo still has the pre-gesture rectangle after the gesture is finally saved")
        }
    }

    @Test
    fun `real external content changes reconcile against committed shapes even when they match the preview`() {
        for (externalX in listOf(8, 9)) {
            val root = TestTmp.create("annotation-session-preview-external").toPath()
            Files.createDirectories(root.resolve("ok_templates"))
            fun edit(file: String, x: Int) = CocoAnnotationEdit(file, 20 to 12, listOf(file to intArrayOf(x, 3, 4, 4)))
            val writer = CocoAnnotationData().also { it.load(root.toString(), "ok_templates") }
            assertTrue(writer.saveAnnotationEdits(listOf(edit("a.png", 2), edit("b.png", 7))))
            val initial = writer.annotationSnapshot()
            val committed = templateAnnotationShapes(initial.data, "b.png")
            val sync = acceptAnnotationSave(mergeShapes(committed), initial.revision)
            val preview = committed.map { it.copy(x = 9) }
            val external = CocoAnnotationData().also { it.load(root.toString(), "ok_templates") }
            assertTrue(external.saveAnnotationEdits(listOf(edit("b.png", externalX))))
            assertTrue(writer.saveAnnotationEdits(listOf(edit("a.png", 3))))
            val saved = writer.annotationSnapshot()
            val canonical = templateAnnotationShapes(saved.data, "b.png")
            val accepted = acceptTemplateAnnotationSave(sync, canonical, saved.revision, committed, 10, preview)
            assertNull(accepted.idRemap,
                "real source edits must reconcile and cancel the old gesture, even if they happen to equal its preview")
            assertEquals(canonical, accepted.shapes)
            assertEquals(externalX, accepted.shapes.single().x)
            assertEquals(mergeShapes(canonical), accepted.sync.local)
            assertEquals(saved.revision, accepted.sync.revision)
            assertFalse(accepted.sync.dirty)
        }
    }
}
