package luna.portfolio

import java.math.BigDecimal

object PortfolioDecimals {
    const val MAX_INPUT_SCALE = 8
    const val MAX_SYMBOL_LENGTH = 24
    private val SYMBOL_REGEX = Regex("^[A-Z0-9._-]+$")
    private val CURRENCY_REGEX = Regex("^[A-Z]{3}$")

    fun parsePositiveDecimal(
        raw: String,
        fieldName: String,
    ): BigDecimal {
        val parsed = parseDecimalInternal(raw, fieldName)
        if (parsed.compareTo(BigDecimal.ZERO) <= 0) {
            throw PortfolioValidationException("$fieldName must be greater than 0, got '$raw'")
        }
        return parsed
    }

    fun parseNonNegativeDecimal(
        raw: String?,
        fieldName: String,
    ): BigDecimal {
        if (raw == null) return BigDecimal.ZERO
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return BigDecimal.ZERO
        val parsed = parseDecimalInternal(trimmed, fieldName)
        if (parsed.compareTo(BigDecimal.ZERO) < 0) {
            throw PortfolioValidationException("$fieldName must be greater than or equal to 0, got '$raw'")
        }
        return parsed
    }

    fun normalizeDecimal(value: BigDecimal): BigDecimal {
        if (value.compareTo(BigDecimal.ZERO) == 0) return BigDecimal.ZERO
        val stripped = value.stripTrailingZeros()
        return if (stripped.scale() < 0) stripped.setScale(0) else stripped
    }

    fun formatPlain(value: BigDecimal): String = normalizeDecimal(value).toPlainString()

    fun normalizeSymbol(raw: String): String {
        val normalized = raw.trim().uppercase()
        if (normalized.isEmpty()) {
            throw PortfolioValidationException("Symbol must not be blank")
        }
        if (normalized.length > MAX_SYMBOL_LENGTH) {
            throw PortfolioValidationException("Symbol must be at most $MAX_SYMBOL_LENGTH characters")
        }
        if (!SYMBOL_REGEX.matches(normalized)) {
            throw PortfolioValidationException(
                "Invalid symbol '$raw': only letters, digits, '.', '-', '_' are allowed",
            )
        }
        return normalized
    }

    fun normalizeCurrency(raw: String): String {
        val normalized = raw.trim().uppercase()
        if (!CURRENCY_REGEX.matches(normalized)) {
            throw PortfolioValidationException("Invalid ISO-4217 currency code '$raw': expected 3 uppercase letters")
        }
        return normalized
    }

    private fun parseDecimalInternal(
        raw: String,
        fieldName: String,
    ): BigDecimal {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            throw PortfolioValidationException("$fieldName must not be blank")
        }
        val parsed =
            try {
                BigDecimal(trimmed)
            } catch (e: NumberFormatException) {
                throw PortfolioValidationException("Invalid decimal for $fieldName: '$raw'")
            }
        val normalized = normalizeDecimal(parsed)
        if (normalized.scale() > MAX_INPUT_SCALE) {
            throw PortfolioValidationException(
                "$fieldName supports at most $MAX_INPUT_SCALE decimal places, got '$raw'",
            )
        }
        return normalized
    }
}
