package com.toasttab.entangler.analyzer.api

import java.security.MessageDigest
import java.util.HexFormat

/** The SHA-256 of [text] as UTF-8, in hexadecimal. */
fun sha256(text: String): String =
    sha256(text.toByteArray())

/** The SHA-256 of [bytes], in hexadecimal. */
fun sha256(bytes: ByteArray): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
