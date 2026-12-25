package com.toasttab.entangler.bridge

import java.util.function.Function

/**
 * What a bridge is asked: values by name. The values are of JDK types only, because a bridge is loaded apart from the worker and
 * shares no other class with it.
 */
typealias Request = Map<String, Any?>

/** What a bridge answers, in the form of a [Request]. */
typealias Reply = Map<String, Any?>

/** An analyzer hosted in a class loader of its own, as the worker calls it. */
typealias Bridge = Function<Request, Reply>
