package anime.sources.animepahe

import kotlin.math.pow

/**
 * Unpacks Dean Edwards' P.A.C.K.E.R. packed JavaScript (`eval(function(p,a,c,k,e,d){...})`).
 * Ported from keiyoushi's JsUnpacker (originally DatL4g/JsUnpacker).
 */
internal object JsUnpacker {
    private val PACKED = Regex("""eval\(function\(p,a,c,k,e,[rd]?""", setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE))
    private val PACKED_EXTRACT = Regex("""\}\s*\('(.*)',\s*(\d+),\s*(\d+),\s*'(.*?)'\.split\('\|'\)""", setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE))
    private val WORD = Regex("""\b\w+\b""")

    fun unpackAndCombine(scriptBlock: String): String? {
        if (!PACKED.containsMatchIn(scriptBlock)) return null
        val unpacked =
            PACKED_EXTRACT.findAll(scriptBlock).mapNotNull { result ->
                val payload = result.groups[1]?.value ?: return@mapNotNull null
                val symtab = result.groups[4]?.value?.split('|') ?: return@mapNotNull null
                val radix = result.groups[2]?.value?.toIntOrNull() ?: 10
                val count = result.groups[3]?.value?.toIntOrNull() ?: return@mapNotNull null
                if (symtab.size != count) return@mapNotNull null
                val unbaser = Unbaser(radix)
                payload.replace(WORD) { match ->
                    val word = match.value
                    val unbased = symtab.getOrNull(unbaser.unbase(word)) ?: ""
                    unbased.ifEmpty { word }
                }
            }
        return unpacked.joinToString(" ").takeIf { it.isNotBlank() }
    }

    private data class Unbaser(private val base: Int) {
        private val selector: Int =
            when {
                base > 62 -> 95
                base > 54 -> 62
                base > 52 -> 54
                else -> 52
            }

        private val dict by lazy {
            if (base in 2..36) {
                null
            } else {
                ALPHABET[selector]?.let { str -> str.indices.associateBy { str[it] } }
            }
        }

        fun unbase(value: String): Int =
            if (base in 2..36) {
                value.toIntOrNull(base) ?: 0
            } else {
                var returnVal = 0
                val valArray = value.toCharArray().reversed()
                for (i in valArray.indices) {
                    val cipher = valArray[i]
                    returnVal += (base.toFloat().pow(i) * (dict?.get(cipher) ?: 0)).toInt()
                }
                returnVal
            }

        companion object {
            private val ALPHABET =
                mapOf(
                    52 to "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOP",
                    54 to "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQR",
                    62 to "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ",
                    95 to " !\"#\$%&\\'()*+,-./0123456789:;<=>?@ABCDEFGHIJKLMNOPQRSTUVWXYZ[\\]^_`abcdefghijklmnopqrstuvwxyz{|}~",
                )
        }
    }
}
