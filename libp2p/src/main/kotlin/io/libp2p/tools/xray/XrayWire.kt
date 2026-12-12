package io.libp2p.tools.xray

import com.google.protobuf.CodedInputStream
import com.google.protobuf.MessageLite
import com.google.protobuf.Parser
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * xray ingest framing (mirrors `proto/xray/wire/wire.go`):
 * 1 type byte, uvarint payload length, protobuf payload.
 */
object XrayWire {
    const val CLIENT_HELLO = 0x01
    const val SERVER_HELLO = 0x02
    const val ENVELOPE = 0x03

    const val MAX_MESSAGE_SIZE = 4 shl 20
    const val INGEST_PROTOCOL_VERSION = 3

    /** Refuses messages the backend would reject, which would drop the whole session. */
    fun write(out: OutputStream, type: Int, msg: MessageLite) {
        val size = msg.serializedSize
        require(size <= MAX_MESSAGE_SIZE) { "xray message of $size bytes is over the $MAX_MESSAGE_SIZE bytes limit" }
        out.write(type)
        msg.writeDelimitedTo(out)
    }

    fun <T> read(input: InputStream, expectedType: Int, parser: Parser<T>): T {
        val type = input.read()
        if (type < 0) throw EOFException()
        if (type != expectedType) throw IOException("Unexpected xray message type $type, expected $expectedType")
        val first = input.read()
        if (first < 0) throw EOFException()
        val length = CodedInputStream.readRawVarint32(first, input)
        if (length < 0 || length > MAX_MESSAGE_SIZE) throw IOException("Invalid xray message length $length")
        val data = input.readNBytes(length)
        if (data.size != length) throw EOFException()
        return parser.parseFrom(data)
    }
}
