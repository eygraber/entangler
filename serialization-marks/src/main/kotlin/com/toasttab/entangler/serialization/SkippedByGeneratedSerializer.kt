/*
 * Copyright (c) 2026 Toast, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.toasttab.entangler.serialization

/**
 * Marks a constructor that the serializer generated for its class does not call: the serializer makes an instance with a
 * constructor of its own. Coverage reports leave a marked constructor out, as JaCoCo does for any annotation whose name holds
 * `Generated`. It belongs on the argument-free constructor of a serializable class that declares its properties in its body,
 * and nowhere else.
 */
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CONSTRUCTOR)
annotation class SkippedByGeneratedSerializer
