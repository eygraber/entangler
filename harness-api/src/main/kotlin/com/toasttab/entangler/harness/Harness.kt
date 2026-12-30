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

package com.toasttab.entangler.harness

import java.nio.file.Path

/**
 * An agent harness that parses hook events, renders replies and configures access to the worker. The worker uses [Event] and
 * [Answer] and discovers implementations through `ServiceLoader`. A harness module must implement this interface and register
 * its class in `META-INF/services`.
 */
interface Harness {
    /** The harness name used by the launcher's `hook` command, HTTP path and event log. */
    val name: String

    /** The harness name shown to the person. */
    val title: String

    /** Installation settings that connect the harness to the worker. */
    val setup: Setup

    /**
     * Whether the agent reads hook output before a tool call. If not, the worker defers its response until the next reply the
     * agent reads.
     */
    val hearsBeforeTools: Boolean
        get() = true

    /** The event a hook's payload describes, or null when it is not one the worker acts on. */
    fun event(payload: HookPayload): Event?

    /** Renders [answer] as hook output for [event]. */
    fun reply(event: Event, answer: Answer): String
}

/** When in a session a hook fires. A moment's [label] is its name in the event log and the stats. */
enum class Moment(
    val label: String
) {
    /** A session starts. */
    SESSION_START("SessionStart"),

    /** The person sends the agent a prompt. */
    PROMPT("UserPromptSubmit"),

    /** The agent is about to call a tool. */
    BEFORE_TOOL("PreToolUse"),

    /** A tool call has returned. */
    AFTER_TOOL("PostToolUse"),

    /** The agent wants to end its turn. */
    STOP("Stop"),

    /** A subagent wants to end. */
    SUBAGENT_STOP("SubagentStop"),
}

/**
 * A harness event in the worker's format.
 *
 * @property harness the harness that reported the event
 * @property moment when in the session its hook fired
 * @property session the harness's id for the session
 * @param agent the subagent whose tool call or end this is, or null when it is the session's own
 * @property cwd the working directory of the session or tool call, or null if not provided
 * @param tool the harness's name for the tool the call uses, for the event log
 * @param command the shell command the tool call runs, or null when it runs none
 * @param edited the files the tool call writes, as absolute paths
 * @param read the file the tool call reads, as an absolute path
 * @param held whether the turn or subagent that wants to end was already kept from ending once
 * @param running the subagents reported as running in the background, or null if not provided
 * @param listed every background task the harness lists, each as its type, status and id, for the event log
 * @param output the tool output, for a harness whose reply replaces it
 * @param mark an identifier that distinguishes events at the same moment in the session, used to detect duplicate hook calls,
 * or null if not provided
 * @param proposed the content an edited file will have once the tool call succeeds, given what it holds now, or null when that
 * cannot be known before the call runs
 */
class Event(
    val harness: Harness,
    val moment: Moment,
    val session: String,
    val agent: String?,
    val cwd: Path?,
    val tool: String?,
    val command: String?,
    val edited: List<Path>,
    val read: Path?,
    val held: Boolean,
    val running: Set<String>?,
    val listed: List<String>,
    val output: String? = null,
    val mark: String? = null,
    val proposed: (current: String?) -> String?,
)

/**
 * The worker's response to an event. An instance with no fields set produces no message.
 *
 * @param advice what the agent is to read
 * @param hold why the turn, or the subagent, may not end yet
 * @param notice a line for the person at the keyboard, which the agent does not see
 */
data class Answer(
    val advice: String? = null,
    val hold: String? = null,
    val notice: String? = null
)

/**
 * Installation settings: hook handlers in a JSON settings file, or an entangler-owned file loaded by the harness.
 *
 * @param directory the settings directory name under the person's home. An install may use the name with a suffix
 * @param file the file in that directory that holds its hooks, as a path from the directory
 * @param owned whether [file] is this tool's own, to be removed once nothing is left in it
 * @param hooks the handlers to add. Where the [layout] is [Layout.WHOLE] they are what the code in [content] does, and are not
 * written
 * @param server the entry that registers the worker as an MCP server, for a harness whose hooks call its tool
 * @param changed the message to display after changing the hooks
 * @param layout how [file] holds hooks
 * @param content the contents of [file] when [layout] is [Layout.WHOLE]. Its first line must be a comment identifying entangler
 * and must stay unchanged between versions
 */
class Setup(
    val directory: String,
    val file: String,
    val owned: Boolean,
    val hooks: List<Hook>,
    val server: Server?,
    val changed: String,
    val layout: Layout = Layout.BY_EVENT,
    val content: String? = null,
) {
    /**
     * The environment variables the harness passes to its hooks. A harness may also run command hooks from another harness's
     * settings. When one of these variables is set, the launcher skips hooks for other harnesses so only this harness reports
     * the session.
     */
    val given: Set<String> = hooks.mapNotNullTo(sortedSetOf()) { (it.handler as? Command)?.directory }

    /** Whether the harness reports every tool call, regardless of matchers. */
    val tellsEveryCall = hooks.any { it.moment == Moment.AFTER_TOOL && it.matcher == null }
}

/** How a harness's settings file holds hooks. */
enum class Layout {
    /** Under `hooks`, each event holds groups of handlers with a matcher, as Claude Code's settings do. */
    BY_EVENT,

    /**
     * Each key of the file names a set of hooks. In a set, an event of a tool call holds groups of handlers with a matcher,
     * and any other event holds handlers, as Antigravity's hooks file does.
     */
    BY_NAME,

    /**
     * An entangler-owned file containing only [Setup.content], such as a pi extension. Writes the whole file, leaving any file
     * whose first line differs from the content's first line untouched.
     */
    WHOLE,
}

/**
 * A handler to install: at [moment], for the tools [matcher] names or for every tool, reach the worker through [handler].
 *
 * @param event what the harness calls the event it fires at that moment
 */
class Hook(
    val moment: Moment,
    val matcher: String?,
    val handler: Handler,
    val event: String = moment.label,
)

/** How a hook reaches the worker, and how many seconds the harness waits for it. */
sealed interface Handler {
    /** How many seconds the harness waits for the hook. */
    val timeout: Int
}

/**
 * Runs the launcher, which starts a worker that is not running.
 *
 * @property directory the environment variable the harness gives the session's directory in, for a harness whose events may
 * not name it, or null to take the directory the hook runs in
 */
class Command(
    override val timeout: Int,
    val directory: String? = null
) : Handler

/** Posts the event to the worker over loopback HTTP. */
class Http(
    override val timeout: Int
) : Handler

/** Calls the worker's MCP tool with the session, its directory and these [fields] of the event. */
class McpTool(
    override val timeout: Int,
    vararg val fields: String
) : Handler

/** Registers the worker as an MCP server using [entry] in the TOML [file] beside the hooks. */
class Server(
    val file: String,
    val entry: String
)

/** What a hook prints when the worker has nothing to say, or could not read the event. */
const val NOTHING = "{}"
