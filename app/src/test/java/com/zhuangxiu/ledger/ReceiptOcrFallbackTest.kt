package com.zhuangxiu.ledger

import com.zhuangxiu.ledger.data.db.PayMethod
import com.zhuangxiu.ledger.domain.ReceiptDraftParser
import com.zhuangxiu.ledger.ui.voice.ReceiptImageException
import com.zhuangxiu.ledger.ui.voice.recognizeReceiptText
import java.io.IOException
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReceiptOcrFallbackTest {
    @Test fun singleEngineOcrProducesWeChatDraft() = runTest {
        val text = recognizeReceiptText {
            "  微信支付\n-¥25.68\n支付成功\n商品说明 午餐\n付款时间 2026-11-24 18:35:07\n付款方式 零钱  "
        }
        val draft = requireNotNull(ReceiptDraftParser.parse(text, LocalDate.of(2026, 11, 26)))
        assertEquals("25.68", draft.amount)
        assertEquals("2026-11-24", draft.date)
        assertEquals("18:35", draft.time)
        assertEquals(PayMethod.WECHAT, draft.payMethod)
    }

    @Test fun blankOcrOutputReturnsEmptyString() = runTest {
        assertEquals("", recognizeReceiptText { "   \n  " })
    }

    @Test fun cancelledRecognitionPropagatesCancellation() = runTest {
        val result = runCatching {
            recognizeReceiptText { throw CancellationException() }
        }
        assertTrue(result.exceptionOrNull() is CancellationException)
    }

    @Test fun failuresWrapErrorTypeWithoutExposingInputPaths() = runTest {
        val ioResult = runCatching {
            recognizeReceiptText { throw IOException("/private/receipt.png") }
        }
        val ioFailure = ioResult.exceptionOrNull() as ReceiptImageException
        assertTrue(ioFailure.message.orEmpty().contains("IOException"))
        assertFalse(ioFailure.message.orEmpty().contains("receipt.png"))

        val linkResult = runCatching {
            recognizeReceiptText { throw UnsatisfiedLinkError("missing lib") }
        }
        val linkFailure = linkResult.exceptionOrNull() as ReceiptImageException
        assertTrue(linkFailure.message.orEmpty().contains("UnsatisfiedLinkError"))
    }
}
