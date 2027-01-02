package to.bitkit.test

import java.net.URI
import java.net.URLDecoder

/** The link Ring returns with for the way back [name] that this link, which opened Ring, gave it. */
fun String.wayBack(name: String): String =
    URLDecoder.decode(URI(this).rawQuery.split('&').single { it.startsWith("$name=") }.substringAfter('='), "UTF-8")

/** The link Ring returns with after an error with [code]. */
fun String.errorBack(code: String): String =
    "${wayBack("x-error")}&errorCode=${code.replace("/", "%2F")}&errorMessage=No"
