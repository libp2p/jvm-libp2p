package io.libp2p.mux.yamux

import io.libp2p.mux.InvalidFrameMuxerException

/**
 * Contains all the permissible values for flags in the <code>yamux</code> protocol.
 */
enum class YamuxFlag(val intFlag: Int) {
    SYN(1),
    ACK(2),
    FIN(4),
    RST(8);

    val asSet: Set<YamuxFlag> = setOf(this)

    companion object {
        val NONE = emptySet<YamuxFlag>()

        private val ALL_FLAGS_MASK = values().fold(0) { acc, flag -> acc or flag.intFlag }

        // The flags field is a bit mask: a frame may carry several flags at once (e.g. ACK and FIN)
        private val flagSets: List<Set<YamuxFlag>> = (0..ALL_FLAGS_MASK).map { mask ->
            values().filter { mask and it.intFlag != 0 }.toSet()
        }

        fun fromInt(flags: Int): Set<YamuxFlag> {
            if (flags and ALL_FLAGS_MASK.inv() != 0) {
                throw InvalidFrameMuxerException("Invalid Yamux flags value: $flags")
            }
            return flagSets[flags]
        }

        fun Set<YamuxFlag>.toInt() = this
            .fold(0) { acc, flag -> acc or flag.intFlag }
    }
}
