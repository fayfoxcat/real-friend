package com.realcheck.wechat.checker

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.path.createTempDirectory

class CheckerCoreTest {

    @Test
    fun `OcrTextNormalizer converts traditional Chinese, strips icon noise, and matches fuzzy names`() {
        assertEquals("发消息", OcrTextNormalizer.normalizeUiLabel("○ 發消息 "))
        assertEquals("转账", OcrTextNormalizer.normalizeUiLabel("□轉賬"))
        assertEquals("通讯录", OcrTextNormalizer.normalizeUiLabel("通訊錄"))
        assertEquals("佩佩", OcrTextNormalizer.cleanContactName("| 佩佩"))

        assertTrue(OcrTextNormalizer.isSimilarName("张佳伟", "张住伟"))
        assertTrue(OcrTextNormalizer.isSimilarName("發財", "发财"))
        assertFalse(OcrTextNormalizer.isSimilarName("张三", "李四"))
    }

    @Test
    fun `ContactsListParser extracts visible friends, skips top actions and status subtitles, and computes watermark`() {
        val w = 1200
        val h = 2670
        val cfg = CheckerConfig()
        val elements = listOf(
            UiElement("通讯录", UiBounds(500, 120, 700, 200)),
            UiElement("新的朋友", UiBounds(200, 320, 450, 380)),
            UiElement("群聊", UiBounds(200, 470, 350, 530)),
            UiElement("A", UiBounds(40, 620, 80, 660)),
            UiElement("| 佩佩", UiBounds(200, 720, 340, 780)),
            // Status subtitle directly below 佩佩 (gap=10, dy=64) -> must be skipped
            UiElement("今天心情不错", UiBounds(200, 790, 500, 838)),
            UiElement("Akram阿克木", UiBounds(200, 960, 480, 1020)),
            UiElement("304个朋友", UiBounds(450, 2280, 750, 2340)),
            UiElement("微信", UiBounds(100, 2500, 200, 2560)),
            UiElement("通讯录", UiBounds(400, 2500, 520, 2560)),
            UiElement("发现", UiBounds(700, 2500, 800, 2560)),
            UiElement("我", UiBounds(1000, 2500, 1080, 2560))
        )

        assertTrue(ContactsListParser.isOnContactsTab(elements, h))
        assertEquals(304, ContactsListParser.extractContactsTotal(elements))

        val (contacts, reachedBottom) = ContactsListParser.extractVisibleContacts(elements, w, h, cfg)
        assertTrue(reachedBottom)
        assertEquals(listOf("佩佩", "Akram阿克木"), contacts.map { it.first })

        // Overlap watermark with 1-char OCR jitter
        val startIdx = ContactsListParser.computeOverlapStartIndex(
            visibleNames = listOf("佩佩", "Akram阿克木", "柏齐天", "鲍霏雨"),
            prevPageNames = listOf("佩佩", "Akram阿克本")
        )
        assertEquals(2, startIdx)
    }

    @Test
    fun `ContactsListParser derives SendMessage button from AudioVideoCall anchor and extracts WeChat ID`() {
        val w = 1200
        val h = 2670
        val els = listOf(
            UiElement("微信号： wxid_test_001", UiBounds(200, 450, 650, 500)),
            UiElement("音视频通话", UiBounds(450, 1500, 750, 1560))
        )
        val ident = ContactsListParser.extractProfileIdentity("张三", els, h)
        assertEquals("wxid_test_001", ident.wechatId)

        val btn = ContactsListParser.findSendMessageButton(els, w, h)
        assertNotNull(btn)
        assertTrue(btn!!.centerY < 1500)
    }

    @Test
    fun `ContactsListParser tolerates partial bottom tabs and noisy top action rows`() {
        val h = 2670
        val cfg = CheckerConfig()

        // Only 2 of 4 bottom tabs recognized by OCR -> still recognized as main screen
        val partialMain = listOf(
            UiElement("通讯录", UiBounds(400, 2500, 520, 2560)),
            UiElement("发现", UiBounds(700, 2500, 800, 2560))
        )
        assertTrue(ContactsListParser.isOnMainScreen(partialMain, h))

        // Top contacts title + top action row without all 4 bottom tabs -> recognized as contacts tab
        val partialContacts = listOf(
            UiElement("通讯录", UiBounds(500, 120, 700, 200)),
            UiElement("新的朋友 3", UiBounds(200, 320, 480, 380))
        )
        assertTrue(ContactsListParser.isOnContactsTab(partialContacts, h))

        // Noisy top rows ("新的朋友 3" or "标签与朋友权限" or "群聊") -> immediately recognized as top
        assertTrue(ContactsListParser.isAtContactsTop(listOf(UiElement("新的朋友 3", UiBounds(200, 320, 480, 380))), cfg))
        assertTrue(ContactsListParser.isAtContactsTop(listOf(UiElement("群聊", UiBounds(200, 470, 350, 530))), cfg))
        assertFalse(ContactsListParser.isAtContactsTop(listOf(UiElement("张三", UiBounds(200, 470, 350, 530))), cfg))
    }

    @Test
    fun `ResultRepository handles dirty checkpoint, atomic writes, error replacement, and concurrent stress`() {
        val dir = createTempDirectory("rf_repo_test").toFile()
        try {
            // 1. Dirty JSON recovery
            File(dir, "checkpoint.json").writeText("{corrupted json", Charsets.UTF_8)
            val repo = ResultRepository(dir)
            repo.loadCheckpoint()
            assertEquals(0, repo.state.value.totalCount)

            // 2. Error record gets replaced by subsequent successful check
            val id1 = FriendIdentity("张三", "wxid_z3")
            repo.addRecord(
                id1,
                CheckRecord(id1.friendId, id1.displayName, id1.wechatId, CheckStatus.ERROR.label, "timeout", repo.nowStr(), 3, "err")
            )
            assertEquals(1, repo.state.value.errorCount)
            repo.addRecord(
                id1,
                CheckRecord(id1.friendId, id1.displayName, id1.wechatId, CheckStatus.DELETED.label, "非好友", repo.nowStr(), 1)
            )
            assertEquals(0, repo.state.value.errorCount)
            assertEquals(1, repo.state.value.deletedCount)
            assertTrue(repo.isKeyProcessed(id1.uniqueKey))

            // 3. Reload checkpoint verifies atomic persistence
            val repo2 = ResultRepository(dir)
            repo2.loadCheckpoint()
            assertEquals(1, repo2.state.value.deletedCount)
            assertTrue(repo2.isKeyProcessed(id1.uniqueKey))

            // 4. Multi-threaded stress test (no ConcurrentModificationException)
            val pool = Executors.newFixedThreadPool(4)
            val errRef = AtomicReference<Throwable?>(null)
            val latch = CountDownLatch(4)
            for (t in 0 until 4) {
                pool.submit {
                    try {
                        for (i in 0 until 40) {
                            val name = "好友_${t}_$i"
                            val ident = FriendIdentity(name, "wx_${t}_$i")
                            repo2.markNameProcessed(name, OcrTextNormalizer.normalizeNameKey(name))
                            repo2.log("INFO", "stress log $t $i")
                            repo2.addRecord(
                                ident,
                                CheckRecord(ident.friendId, name, ident.wechatId, CheckStatus.NORMAL.label, "ok", repo2.nowStr(), 1),
                                immediateFlush = (i % 10 == 0)
                            )
                        }
                    } catch (e: Throwable) {
                        errRef.compareAndSet(null, e)
                    } finally {
                        latch.countDown()
                    }
                }
            }
            latch.await()
            pool.shutdownNow()
            assertEquals(null, errRef.get())
            repo2.flush()
            assertEquals(161, repo2.state.value.totalCount)
        } finally {
            dir.deleteRecursively()
        }
    }
}
