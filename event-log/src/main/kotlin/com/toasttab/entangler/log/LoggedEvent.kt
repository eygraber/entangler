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

package com.toasttab.entangler.log

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/**
 * A line of the event log: what handling one hook event did. It holds file paths and what the analyzers said, and never a
 * file's content.
 *
 * @property at when the event was handled, in epoch milliseconds
 * @property session the id of the session the event is of
 * @property harness the name of the harness that sent it
 * @property event the moment's name, such as `PostToolUse`
 * @property agent the subagent whose event it is, or null for the session's own agent
 * @property tool the harness's name for the tool a tool call uses, or null of any other event
 * @property micros how long handling it took
 * @property pending how many analyses had not finished when the reply was due
 * @property withheld how many findings went unsaid because their analyzer could not be believed
 * @property later how many findings the reply had no room for
 * @property blocked whether the reply kept a turn or a subagent from ending
 * @property unresolved at a turn's end, how many findings the session introduced are still there
 * @property resolved at a turn's end, how many findings the agent was told about are gone
 * @property unanalyzed at a turn's end, how many of the session's files an analyzer could not say anything about
 * @property listed the background tasks the harness listed, each as its type, status and id
 * @property released the subagents a turn's end took to have stopped
 * @property tasks what was made of the Gradle tasks a shell command asked for
 * @property analyses the analyses that went into the reply
 * @property told the findings the reply told the agent for the first time
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class LoggedEvent(
    @EncodeDefault val at: Long = 0,
    @EncodeDefault val session: String = "",
    @EncodeDefault val harness: String = "",
    @EncodeDefault val event: String = "",
    val agent: String? = null,
    @EncodeDefault val tool: String? = null,
    @EncodeDefault val micros: Long = 0,
    @EncodeDefault val pending: Int = 0,
    @EncodeDefault val withheld: Int = 0,
    @EncodeDefault val later: Int = 0,
    @EncodeDefault val blocked: Boolean = false,
    val unresolved: Int? = null,
    val resolved: Int? = null,
    val unanalyzed: Int? = null,
    val listed: List<String>? = null,
    val released: List<String>? = null,
    val tasks: TasksAsked? = null,
    @EncodeDefault val analyses: List<LoggedAnalysis> = emptyList(),
    @EncodeDefault val told: List<ToldFinding> = emptyList(),
) {
    /** The event as its line in the log, without the line's end. */
    fun line(): String =
        FORMAT.encodeToString(this)

    companion object {
        /** The event [line] holds, or null when the line holds something else. */
        fun read(line: String): LoggedEvent? =
            try {
                FORMAT.decodeFromString<LoggedEvent>(line)
            } catch (_: SerializationException) {
                null
            }
    }
}

/**
 * One analyzer's analysis of one file.
 *
 * @property file the file's path
 * @property analyzer the analyzer's id
 * @property outcome how the analysis ended
 * @property micros how long the analysis took
 * @property cached whether the result was one the worker already had
 * @property findings how many findings the analyzer reported
 * @property note the start of what the analyzer said went wrong, or null when nothing did
 * @property against what a run that did not resolve the file's types compiled it against, or null of any other run
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class LoggedAnalysis(
    @EncodeDefault val file: String = "",
    @EncodeDefault val analyzer: String = "",
    @EncodeDefault val outcome: String = "",
    @EncodeDefault val micros: Long = 0,
    @EncodeDefault val cached: Boolean = false,
    @EncodeDefault val findings: Int = 0,
    @EncodeDefault val note: String? = null,
    val against: String? = null,
)

/** A finding the agent was told: the [file] and [line] it is at, and which [rule] of which [analyzer] reported it. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class ToldFinding(
    @EncodeDefault val file: String = "",
    @EncodeDefault val analyzer: String = "",
    @EncodeDefault val rule: String = "",
    @EncodeDefault val line: Int = 0,
)

/**
 * What was made of the Gradle tasks a shell command asked for.
 *
 * @property asked the tasks that repeat analyzers, separated by spaces
 * @property verdict what the analyzers said in their place
 * @property about the tasks the verdict answers for, separated by spaces
 * @property files how many source files the branch changes
 * @property findings how many findings the branch introduces
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class TasksAsked(
    @EncodeDefault val asked: String = "",
    @EncodeDefault val verdict: String = "",
    @EncodeDefault val about: String = "",
    @EncodeDefault val files: Int = 0,
    @EncodeDefault val findings: Int = 0,
)

private val FORMAT =
    Json {
        ignoreUnknownKeys = true
    }
