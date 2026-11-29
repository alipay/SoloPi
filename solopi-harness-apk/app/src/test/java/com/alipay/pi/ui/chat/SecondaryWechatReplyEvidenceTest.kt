package com.alipay.pi.ui.chat

import com.alipay.pi.service.notification.secondaryWechatTextHash
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SecondaryWechatReplyEvidenceTest {
    private val app = ReviewRect(0, 0, 1000, 2200)
    private val regions = SecondaryReviewRegions(ReviewRect(330, 130, 670, 185), ReviewRect(130, 2070, 800, 2145))
    private val incoming = line("hello test", 176, 1930, 320, 1990)
    private val hash = secondaryWechatTextHash(incoming.text)

    private fun line(text: String, l: Int, t: Int, r: Int, b: Int) =
        WechatOcrLine(text, ReviewRect(l, t, r, b), "CHINESE")

    @Test fun aPartialNicknameMustResolveToOneCandidate() {
        val name = "余亮（太玄）"
        assertEquals(name, matchWechatReplyContact(listOf(name, "北冥"), "余亮") { it })
        assertEquals(name, matchWechatReplyContact(listOf(name, "北冥"), "太玄") { it })
        assertEquals("太玄", matchWechatReplyContact(listOf("太玄", "太玄工作"), "太玄") { it })
        assertNull(matchWechatReplyContact(listOf("太玄工作", "太玄测试"), "太玄") { it })
        assertNull(matchWechatReplyContact(listOf("太玄工作"), "太") { it })
        assertEquals("测试联系入", matchWechatReplyContact(listOf("测试联系入"), "测试联系人") { it })
        assertNull(matchWechatReplyContact(listOf("测试联系入", "测试联系仁"), "测试联系人") { it })
    }

    @Test fun onlyTheUniqueRecentLeftAlignedMessageMatches() {
        assertEquals(incoming.text, wechatLatestIncoming(listOf(incoming), app, regions, hash))
        assertNull(wechatLatestIncoming(listOf(incoming.copy(bounds = ReviewRect(650, 1930, 815, 1990))), app, regions, hash))
        assertNull(wechatLatestIncoming(listOf(incoming, line("another", 660, 2000, 795, 2040)), app, regions, hash))
        assertNull(wechatLatestIncoming(listOf(incoming), app, regions, secondaryWechatTextHash("different")))
    }

    @Test fun olderIdenticalTextDoesNotBlockTheLastIncomingBubble() {
        val older = incoming.copy(bounds = ReviewRect(176, 1610, 320, 1670))
        val secondReading = line(incoming.text, 180, 1932, 319, 1988).copy(engine = "LATIN")
        val body = listOf(older, secondReading, incoming)
        assertEquals(incoming.text, wechatLatestIncoming(body, app, regions, hash))
        assertNull(wechatLatestIncoming(body + line(incoming.text, 650, 1920, 815, 1960), app, regions, hash))
        assertNull(wechatLatestIncoming(body + line(incoming.text, 650, 2000, 815, 2040), app, regions, hash))
        assertNull(wechatLatestIncoming(body + line("another", 176, 2000, 350, 2040), app, regions, hash))
    }

    @Test fun historicalTextMustBeInAnIncomingBubbleAtTheVisibleTail() {
        fun tail(newContent: ReviewRect? = null, bubble: Boolean = true) =
            wechatBacklogAtVisibleTail(app, regions.draft, incoming.bounds) { x, y ->
                val point = ReviewRect(x, y, x + 1, y + 1)
                when {
                    newContent?.contains(point) == true -> 0x00bc65
                    bubble && x in 159..335 && y in 1900..2010 -> 0xffffff
                    else -> 0xededed
                }
            }

        assertTrue(tail())
        assertFalse(tail(bubble = false))
        assertFalse(tail(ReviewRect(610, 2042, 850, 2066)))
        assertFalse(tail(ReviewRect(170, 2041, 340, 2060)))
    }

    @Test fun draftExpansionUsesTheConversationSeparatorEvenWhenToolbarPaddingChanges() {
        val written = regions.copy(draft = regions.draft.copy(top = 1940))
        fun read(regions: SecondaryReviewRegions, separator: Int, broken: Boolean = false) =
            wechatConversationBottom(app, regions.draft) { x, y ->
                when {
                    y < separator -> if (x >= 990) 0xa4a4a4 else 0xededed
                    y == separator && !(broken && x == 500) -> 0xd2d2d2
                    else -> 0xf7f7f7
                }
            }
        val before = read(regions, 2037)
        val after = read(written, 1916)
        assertEquals(2037, before)
        assertEquals(1916, after)
        assertNull(read(written, 1916, broken = true))

        val displacement = requireNotNull(after) - requireNotNull(before)
        val moved = incoming.bounds.copy(top = incoming.bounds.top + displacement, bottom = incoming.bounds.bottom + displacement)
        val baseline = requireNotNull(wechatIncomingBand(app, regions, incoming.bounds, before))
        val current = requireNotNull(wechatIncomingBand(app, written, moved, after))
        assertEquals(baseline.copy(top = baseline.top + displacement, bottom = baseline.bottom + displacement), current)
        assertEquals(app.left, current.left)
        assertEquals(984, current.right)
        assertNull(wechatIncomingBand(app, written, moved, moved.bottom - 1))
    }

    @Test fun chatBandMayIgnoreBlankMarginButMustIncludeAnyNewerBubble() {
        fun end(separator: Int, bubbleBottom: Int, hasNewBubble: Boolean = false) =
            wechatConversationContentEnd(app, separator) { x, y ->
                when {
                    x in 160..350 && y in bubbleBottom - 55 until bubbleBottom -> 0xffffff
                    hasNewBubble && x in 685..820 && y in 2010..2044 -> 0x9aff60
                    x >= 990 -> 0xa4a4a4
                    else -> 0xededed
                }
            }
        assertEquals(2008, end(2060, 2008))
        assertEquals(2008, end(2040, 2008))
        assertEquals(2045, end(2060, 2008, hasNewBubble = true))
        assertNull(end(2050, 2008, hasNewBubble = true))
    }

    @Test fun targetedRereadEndsAboveTheComposerAndExcludesAvatars() {
        val crop = requireNotNull(wechatRecentIncomingCrop(app, regions, 2037))
        assertEquals(ReviewRect(140, 1797, 860, 2037), crop)
        assertTrue(crop.contains(incoming.bounds))
        assertFalse(crop.intersects(regions.draft))
        assertNull(wechatRecentIncomingCrop(app, regions, regions.draft.bottom))
    }

    @Test fun opensTheAvatarAboveTheFirstContactLabel() {
        val header = line("聊天信息", 430, 176, 570, 214)
        val contact = line("太玄...", 48, 493, 158, 522)
        assertEquals(103 to 413, wechatPrivateProfilePoint(listOf(header, contact), app))
        assertNull(wechatPrivateProfilePoint(listOf(contact), app))
        assertNull(wechatPrivateProfilePoint(listOf(header, contact, line("其他", 50, 539, 145, 570)), app))
    }

    @Test fun verifiedPrivateDetailsCanLocateTheUniqueContactWhenTheTitleIsMissing() {
        val largerWindow = ReviewRect(0, 0, 1200, 2608)
        val contact = line("北冥", 87, 560, 163, 598)
        val settingsRow = line("添加", 190, 561, 232, 598)
        val lines = listOf(contact, settingsRow)
        assertEquals(125 to 464, wechatPrivateProfilePoint(lines, largerWindow, verifiedDetailsContact = "北冥"))
        assertNull(wechatPrivateProfilePoint(lines, largerWindow))
        assertNull(wechatPrivateProfilePoint(lines, largerWindow, verifiedDetailsContact = "太玄"))
        assertNull(wechatPrivateProfilePoint(lines + contact.copy(bounds = ReviewRect(89, 618, 165, 654)),
            largerWindow, verifiedDetailsContact = "北冥"))
    }

    @Test fun afterSendRequiresOneNewReplyBelowTheIncomingMessageAndAnEmptyDraft() {
        val sent = line("收到", 765, 1910, 865, 1950)
        val anchor = incoming.copy(bounds = ReviewRect(176, 1830, 320, 1890))
        val before = listOf(incoming, line("收到", 200, 2080, 300, 2125))
        fun confirms(after: List<WechatOcrLine>, baseline: List<WechatOcrLine> = before) =
            wechatReplyAppearedAfterIncoming(baseline, after, app, regions, regions, incoming.text, sent.text)
        assertTrue(confirms(listOf(anchor, sent, sent.copy(engine = "LATIN"))))
        assertFalse(confirms(listOf(anchor, sent, sent.copy(bounds = ReviewRect(765, 1980, 865, 2020)))))
        assertFalse(confirms(listOf(anchor, sent, line("仍有草稿", 200, 2080, 340, 2125))))
        assertFalse(confirms(listOf(sent)))
        assertFalse(confirms(listOf(anchor, sent), listOf(anchor, sent)))
    }

    @Test fun confirmsAReplyBelowTheLastOfTwoIdenticalIncomingBubbles() {
        val older = line(incoming.text, 176, 1570, 320, 1630)
        val anchor = line(incoming.text, 176, 1800, 320, 1860)
        val sent = line("收到", 765, 1910, 865, 1950)
        val olderReply = line(sent.text, 765, 1700, 865, 1740)
        val before = listOf(older, olderReply, incoming)
        fun confirms(after: List<WechatOcrLine>) =
            wechatReplyAppearedAfterIncoming(before, after, app, regions, regions, incoming.text, sent.text)
        assertTrue(confirms(listOf(older, olderReply, anchor, sent)))
        assertFalse(confirms(listOf(older, olderReply, anchor)))
        assertFalse(confirms(listOf(older, olderReply, anchor, sent, incoming.copy(bounds = ReviewRect(176, 1980, 320, 2040)))))
        assertFalse(confirms(listOf(older, olderReply, anchor, line(incoming.text, 110, 1790, 160, 1840), sent)))
    }

    @Test fun wrappedReplyLinesMustShareTheSameBubble() {
        val anchor = incoming.copy(bounds = ReviewRect(176, 1700, 320, 1740))
        val first = line("这是一条", 640, 1810, 860, 1840)
        val second = line("换行回复。", 641, 1852, 815, 1881)
        fun confirms(sameBubble: Boolean, reply: String = "这是一条换行回复.") = wechatReplyAppearedAfterIncoming(
            listOf(incoming), listOf(anchor, first, second), app, regions, regions, incoming.text, reply,
            sharesOutgoingBubble = { a, b ->
                wechatLinesShareOutgoingBubble(a, b, app) { _, y ->
                    if (sameBubble || y !in 1840..1851) 0x9ae961 else 0xededed
                }
            },
        )
        assertTrue(confirms(true))
        assertFalse(confirms(false))
        assertFalse(confirms(true, "这是一条换行消息."))
    }

    @Test fun confirmsWideOutgoingTextOnlyWithBubbleEvidence() {
        val anchor = incoming.copy(bounds = ReviewRect(176, 1790, 320, 1830))
        val reply = line("一行较宽的回复", 172, 1900, 825, 1940)
        fun confirms(green: Boolean, baseline: List<WechatOcrLine> = listOf(anchor)) =
            wechatReplyAppearedAfterIncoming(baseline, listOf(anchor, reply), app, regions, regions,
                incoming.text, reply.text, hasOutgoingBubbleFill = {
                    wechatOutgoingBubbleFill(it, app) { _, _ -> if (green) 0x9ae961 else 0xffffff }
                })
        assertTrue(confirms(true))
        assertFalse(confirms(false))
        assertFalse(confirms(true, listOf(anchor, reply)))
    }

    @Test fun wrappedOutgoingOcrBoundsMayOverlapSlightly() {
        val first = ReviewRect(172, 1800, 825, 1844)
        val second = ReviewRect(174, 1839, 800, 1883)
        assertTrue(wechatLinesShareOutgoingBubble(first, second, app) { _, _ -> 0x9ae961 })
        assertFalse(wechatLinesShareOutgoingBubble(first, second, app) { _, y ->
            if (y == 1841) 0xededed else 0x9ae961
        })
        assertFalse(wechatLinesShareOutgoingBubble(first, first, app) { _, _ -> 0x9ae961 })
    }

    @Test fun previewBelongsToTheSelectedRowAndCannotDisambiguateTwoNames() = runBlocking {
        val footer = listOf("微信", "通讯录", "发现", "我").mapIndexed { index, name ->
            line(name, 100 + 220 * index, 2050, 174 + 220 * index, 2100)
        }
        val listTitle = line("微信", 460, 130, 550, 183)
        val first = line("测试联系人", 180, 260, 340, 310)
        val second = line("另一个人", 180, 510, 330, 560)
        val rows = footer + listTitle + listOf(first, line("上午 9:01", 810, 260, 905, 310),
            line("hello test", 180, 320, 350, 370), second, line("11月6日", 810, 510, 905, 560),
            line("different", 180, 570, 340, 620))
        assertEquals(first.text, wechatReplyPreviewRow(rows, app, first.text, hash)?.title)
        assertEquals(first.text, wechatReplyPreviewRow(rows, app, "测试", hash)?.title)
        val incomplete = rows.filterNot { it.text == "different" } + line("clipped", 100, 175, 200, 195)
        assertEquals(first.text, wechatReplyPreviewRow(incomplete, app, "测试", hash)?.title)
        assertNull(wechatReplyPreviewRow(incomplete.map { if (it == second) it.copy(text = first.text) else it }, app, "测试", hash))
        assertNull(wechatReplyPreviewRow(rows, app, second.text, hash))
        assertNull(wechatReplyPreviewRow(rows.map { if (it == second) it.copy(text = first.text) else it }, app, first.text, hash))

        val titleOnly = wechatReplyPreviewRow(rows, app, second.text, hash, allowNicknameNavigation = true)
        assertEquals(second.bounds, titleOnly?.rowBounds)
        val draft = rows.map { if (it.text == "different") it.copy(text = "[草稿] 待发") else it }
        assertNull(wechatReplyPreviewRow(draft, app, second.text, hash, allowNicknameNavigation = true))
        assertEquals(hash, wechatReplyPreviewRow(rows, app, first.text, null)?.previewHash)
        assertNull(wechatReplyPreviewRow(draft, app, second.text, null))
        assertNull(wechatReplyPreviewRow(rows.map { if (it.text == "different") it.copy(text = "[图片]") else it },
            app, second.text, null))
        val ambiguous = rows.map { if (it == first) it.copy(text = second.text) else it }
        assertNull(wechatReplyPreviewRow(ambiguous, app, second.text, hash, allowNicknameNavigation = true))
    }

    @Test fun recoversMissedPageMarkersWithoutUsingCropsAsConversationEvidence() = runBlocking {
        val contact = line("测试联系人", 180, 260, 340, 310)
        val preview = line(incoming.text, 180, 320, 350, 370)
        val header = line("微信(1)", 445, 130, 555, 183)
        val footer = listOf("微信", "通讯录", "发现", "我").mapIndexed { index, name ->
            line(name, 100 + 220 * index, 2050, 174 + 220 * index, 2100)
        }
        val requested = mutableListOf<ReviewRect>()
        suspend fun verify(full: List<WechatOcrLine>, bottom: List<WechatOcrLine> = footer) =
            wechatReplyPreviewRow(full, app, contact.text, hash, recognizeMarkerCrop = { region ->
                requested.add(region)
                if (region.top == 0) listOf(header, preview) else bottom
            })

        assertEquals(contact.text, verify(listOf(contact, preview))?.title)
        assertEquals(listOf(ReviewRect(0, 0, 1000, 366), ReviewRect(0, 1760, 1000, 2200)), requested)
        assertNull(verify(listOf(contact, preview), footer.filterNot { it.text == "发现" }))
        assertNull(verify(listOf(contact, preview), footer.reversed().mapIndexed { index, marker ->
            marker.copy(bounds = footer[index].bounds)
        }))
        assertNull(verify(listOf(contact)))
        requested.clear()
        assertEquals(contact.text, verify(listOf(header, contact, preview) + footer)?.title)
        assertTrue(requested.isEmpty())
    }
}
