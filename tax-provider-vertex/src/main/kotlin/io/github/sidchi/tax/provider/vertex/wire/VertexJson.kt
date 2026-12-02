package io.github.sidchi.tax.provider.vertex.wire

import com.fasterxml.jackson.core.StreamWriteFeature
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.jacksonMapperBuilder

/** The one JSON mapper for the wire model. Thread-safe once built, so it is shared. */
internal object VertexJson {
    val mapper: ObjectMapper = jacksonMapperBuilder()
        // Money goes over the wire as plain decimals (`90.00`), never in exponent notation (`9E+1`).
        .enable(StreamWriteFeature.WRITE_BIGDECIMAL_AS_PLAIN)
        // Read every JSON decimal exactly, never through a double.
        .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        // The provider may add fields at any time; only a missing or malformed field we use is an error.
        .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        // A tax result we don't know maps to UNRECOGNIZED and is rejected explicitly, instead of a parse error.
        .enable(DeserializationFeature.READ_UNKNOWN_ENUM_VALUES_USING_DEFAULT_VALUE)
        .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
        .build()
}
