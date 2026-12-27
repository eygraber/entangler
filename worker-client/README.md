# Worker client

What the [bench](../bench/README.md) and [regression](../regression/README.md) commands share to reach a running worker from outside it.

| File | What it holds |
|---|---|
| `Installation.kt` | An entangler checkout: its launcher, socket, event log and port file, found from the directory a program was built in |
| `Worker.kt` | Requests over the worker's socket, the launcher's commands, the events the worker logged for a session, and accessors for the JSON in them |
| `Processes.kt` | Running a command with its input, in a directory and within a time limit |

Nothing here is part of the worker: the module depends on no other module of the build.
