package io.screenstream.verifier.internal

import java.security.MessageDigest
import kotlin.io.encoding.Base64

internal val base64Url = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)

internal fun ByteArray.base64UrlDigest(algorithm: String): String = base64Url.encode(MessageDigest.getInstance(algorithm).digest(this))
