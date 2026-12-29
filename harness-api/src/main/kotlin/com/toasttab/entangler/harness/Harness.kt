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
 * An agent harness as the worker knows one: how its hook events read, what its hooks print in reply, and how its installs are
 * pointed at the worker. The worker deals in [Event] and [Answer] and finds its harnesses with a `ServiceLoader`, so a module
 * that implements this and names its class in `META-INF/services` is all a harness takes.
 */
interface Harness {
    /** What the launcher's `hook` command, the HTTP path and the event log call it. */
    val name: String

    /** What a person calls it. */
    val title: String

    /** How its installs are pointed at the worker. */
    val setup: Setup

    /**
     * Whether the agent reads what a hook prints before a tool call. Where it does not, the worker says nothing then and keeps
     * what it has to say for the next reply the agent reads.
     */
    val hearsBeforeTools: Boolean
        get() = true

    /** The event a hook's payload describes, or null when it is not one the worker acts on. */
    fun event(payload: HookPayload): Event?

    /** What its hook prints for [answer] to [event]. */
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
 * What a harness told the worker, in the worker's terms.
 *
 * @property harness the harness that told it
 * @property moment when in the session its hook fired
 * @property session the harness's id for the session
 * @param agent the subagent whose tool call or end this is, or null when it is the session's own
 * @property cwd the directory the session or its tool call works in, or null when the harness does not say
 * @param tool the harness's name for the tool the call uses, for the event log
 * @param command the shell command the tool call runs, or null when it runs none
 * @param edited the files the tool call writes, as absolute paths
 * @param read the file the tool call reads, as an absolute path
 * @param held whether the turn or subagent that wants to end was already kept from ending once
 * @param running the subagents the harness says are still at work in the background, or null when it does not say
 * @param listed every background task the harness lists, each as its type, status and id, for the event log
 * @param output what the tool call printed, for a harness whose reply to a tool call replaces that
 * @param mark what tells this event from any other of its moment in the session, for a harness that may run a hook twice for
 * one event, or null when its events carry nothing of the kind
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
 * What the worker says to an event. One with nothing set says nothing.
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
 * How a harness's installs are pointed at the worker: handlers added to the hooks in a JSON settings file, or a file of this
 * tool's own that the harness loads.
 *
 * @param directory the name of its settings directory under the person's home. An install may use one named after it with a suffix
 * @param file the file in that directory that holds its hooks, as a path from the directory
 * @param owned whether [file] is this tool's own, to be removed once nothing is left in it
 * @param hooks the handlers to add. Where the [layout] is [Layout.WHOLE] they are what the code in [content] does, and are not
 * written
 * @param server the entry that registers the worker as an MCP server, for a harness whose hooks call its tool
 * @param changed what to tell the person once the hooks are not as they were
 * @param layout how [file] holds hooks
 * @param content what [file] holds where the [layout] is [Layout.WHOLE]. Its first line marks the file as this tool's, so it
 * says so in a comment and stays as it is from one version to the next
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
     * The environment variables the harness gives a hook it runs. A harness may run the command hooks in another's settings
     * beside its own, and its own hooks tell the worker of that session, so the launcher says nothing for a hook of any other
     * harness where one of these is set.
     */
    val given: Set<String> = hooks.mapNotNullTo(sortedSetOf()) { (it.handler as? Command)?.directory }

    /** Whether the harness tells of every tool call, and not only of the tools a matcher names. */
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
     * The file is this tool's own and holds [Setup.content] alone, as an extension that pi loads does. It is written whole,
     * and one whose first line is not that of the content is another's and is left alone.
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

/** The lines, [entry], that register the worker as an MCP server in [file], a TOML file beside the hooks. */
class Server(
    val file: String,
    val entry: String
)

/** What a hook prints when the worker has nothing to say, or could not read the event. */
const val NOTHING = "{}"
