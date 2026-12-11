package luna.portfolio

import java.math.BigDecimal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class PortfolioDecimalsTest {
    @Test
    fun `parses positive quantity including US fractional shares and TW integer shares`() {
        assertEquals(BigDecimal("0.25"), PortfolioDecimals.parsePositiveDecimal("0.25", "quantity"))
        assertEquals(BigDecimal("1000"), PortfolioDecimals.parsePositiveDecimal("1000.00", "quantity"))
        assertEquals(BigDecimal("0.00012345"), PortfolioDecimals.parsePositiveDecimal("0.00012345", "quantity"))
    }

    @Test
    fun `rejects zero negative blank or excessive precision positive decimals`() {
        assertFailsWith<PortfolioValidationException> { PortfolioDecimals.parsePositiveDecimal("0", "quantity") }
        assertFailsWith<PortfolioValidationException> { PortfolioDecimals.parsePositiveDecimal("-5", "quantity") }
        assertFailsWith<PortfolioValidationException> { PortfolioDecimals.parsePositiveDecimal("   ", "quantity") }
        assertFailsWith<PortfolioValidationException> { PortfolioDecimals.parsePositiveDecimal("abc", "price") }
        assertFailsWith<PortfolioValidationException> {
            PortfolioDecimals.parsePositiveDecimal("0.123456789", "quantity")
        }
    }

    @Test
    fun `parses non-negative fee and tax with zero default`() {
        assertEquals(BigDecimal.ZERO, PortfolioDecimals.parseNonNegativeDecimal(null, "fee"))
        assertEquals(BigDecimal.ZERO, PortfolioDecimals.parseNonNegativeDecimal("0", "fee"))
        assertEquals(BigDecimal("20"), PortfolioDecimals.parseNonNegativeDecimal("20.00", "fee"))
        assertEquals(BigDecimal("1.45"), PortfolioDecimals.parseNonNegativeDecimal("1.45", "tax"))
        assertFailsWith<PortfolioValidationException> { PortfolioDecimals.parseNonNegativeDecimal("-0.01", "fee") }
    }

    @Test
    fun `normalizes market symbol and default currency`() {
        assertEquals(StockMarket.US, StockMarket.parse("us"))
        assertEquals(StockMarket.TW, StockMarket.parse(" TW "))
        assertFailsWith<PortfolioValidationException> { StockMarket.parse("JP") }

        assertEquals("USD", StockMarket.US.defaultCurrency)
        assertEquals("TWD", StockMarket.TW.defaultCurrency)

        assertEquals("AAPL", PortfolioDecimals.normalizeSymbol(" aapl "))
        assertEquals("2330", PortfolioDecimals.normalizeSymbol("2330"))
        assertEquals("BRK.B", PortfolioDecimals.normalizeSymbol("brk.b"))
        assertFailsWith<PortfolioValidationException> { PortfolioDecimals.normalizeSymbol("   ") }
        assertFailsWith<PortfolioValidationException> { PortfolioDecimals.normalizeSymbol("AAPL 123") }

        assertEquals("USD", PortfolioDecimals.normalizeCurrency("usd"))
        assertFailsWith<PortfolioValidationException> { PortfolioDecimals.normalizeCurrency("US") }
        assertFailsWith<PortfolioValidationException> { PortfolioDecimals.normalizeCurrency("123") }
    }

    @Test
    fun `formats decimals cleanly without trailing zeros or scientific notation`() {
        assertEquals("0", PortfolioDecimals.formatPlain(BigDecimal("0.0000")))
        assertEquals("1000", PortfolioDecimals.formatPlain(BigDecimal("1000.00")))
        assertEquals("123.45", PortfolioDecimals.formatPlain(BigDecimal("123.4500")))
        assertEquals("0.00000001", PortfolioDecimals.formatPlain(BigDecimal("1E-8")))
    }
}
