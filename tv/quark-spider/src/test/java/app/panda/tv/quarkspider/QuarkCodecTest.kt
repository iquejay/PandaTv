package app.panda.tv.quarkspider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QuarkCodecTest {

    @Test
    fun base64UrlMatchesReferenceVectors() {
        assertEquals("", QuarkCodec.b64UrlEncode(""))
        assertEquals("YQ", QuarkCodec.b64UrlEncode("a"))
        assertEquals("YWI", QuarkCodec.b64UrlEncode("ab"))
        assertEquals("YWJj", QuarkCodec.b64UrlEncode("abc"))
        assertEquals("5Lit5paH", QuarkCodec.b64UrlEncode("中文"))
        assertEquals("56ysMembhg", QuarkCodec.b64UrlEncode("第1集"))
        assertEquals("5rWL6K-VIOWQjeWtly5tcDQ", QuarkCodec.b64UrlEncode("测试 名字.mp4"))
    }

    @Test
    fun base64UrlRoundTripsUtf8AndIsUrlSafe() {
        for (text in listOf("", "a", "ab", "abc", "第1集", "测试 名字.mp4", "a/b+c=d", "emoji \uD83D\uDE00 end")) {
            val encoded = QuarkCodec.b64UrlEncode(text)
            assertTrue("no padding expected: $encoded", !encoded.contains('='))
            assertTrue("no + or / expected: $encoded", encoded.none { it == '+' || it == '/' })
            assertEquals(text, QuarkCodec.b64UrlDecode(encoded))
        }
    }

    @Test
    fun ownIdRoundTrip() {
        val id = QuarkCodec.encodeOwnId("fid-123", "剧名 第1集.mp4", false)
        assertEquals("own:fid-123|${QuarkCodec.b64UrlEncode("剧名 第1集.mp4")}|0", id)
        val ref = QuarkCodec.parseOwnId(id)!!
        assertEquals("fid-123", ref.fid)
        assertEquals("剧名 第1集.mp4", ref.name)
        assertEquals(false, ref.isFolder)

        val folder = QuarkCodec.parseOwnId(QuarkCodec.encodeOwnId("dir-9", "PandaTV转存", true))!!
        assertTrue(folder.isFolder)
    }

    @Test
    fun ownIdRejectsMalformed() {
        assertNull(QuarkCodec.parseOwnId("share:abc|pwd|fid|name"))
        assertNull(QuarkCodec.parseOwnId("own:onlyfid"))
        assertNull(QuarkCodec.parseOwnId("own:|name|1"))
    }

    @Test
    fun shareIdRoundTripAllowsEmptyFidForRoot() {
        val id = QuarkCodec.encodeShareId("abcd1234", "77aa", "", "分享 标题")
        assertEquals("share:abcd1234|77aa||${QuarkCodec.b64UrlEncode("分享 标题")}", id)
        val ref = QuarkCodec.parseShareId(id)!!
        assertEquals("abcd1234", ref.shareId)
        assertEquals("77aa", ref.pwd)
        assertEquals("", ref.fid)
        assertEquals("分享 标题", ref.name)
    }

    @Test
    fun shareIdRoundTripWithFidAndNoPwd() {
        val id = QuarkCodec.encodeShareId("abcd1234", "", "fid-77", "第1集")
        val ref = QuarkCodec.parseShareId(id)!!
        assertEquals("", ref.pwd)
        assertEquals("fid-77", ref.fid)
        assertEquals("第1集", ref.name)
    }

    @Test
    fun shareIdRejectsMalformed() {
        assertNull(QuarkCodec.parseShareId("own:fid|name|1"))
        assertNull(QuarkCodec.parseShareId("share:abcd1234|pwd|fid"))
        assertNull(QuarkCodec.parseShareId("share:|pwd|fid|name"))
    }

    @Test
    fun mergeCookiesKeepsOrderAndRotatesValues() {
        val base = "__puus=old; __pus=stay; c=3"
        val merged = QuarkCodec.mergeCookies(base, listOf("__puus=new; Path=/; HttpOnly", "Video-Auth=tok-1; Path=/"))
        assertEquals("__puus=new; __pus=stay; c=3; Video-Auth=tok-1", merged)
    }

    @Test
    fun mergeCookiesToleratesEmptyInputs() {
        assertEquals("", QuarkCodec.mergeCookies("", emptyList()))
        assertEquals("a=1", QuarkCodec.mergeCookies("a=1;", emptyList()))
        assertEquals("x=y", QuarkCodec.mergeCookies("", listOf("x=y; Path=/")))
    }
}
