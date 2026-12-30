# Ghi for GoLand

GoLand support for the [Ghi programming language](https://github.com/arm092/ghi). The plugin recognizes `.ghi` files and provides syntax highlighting, navigation, completion, parameter hints, rename support, formatting, compiler diagnostics, build and run actions, and debugging with GoLand's bundled Delve.

## Requirements

- GoLand 2025.1 or newer (platform build 251+) with its bundled Go plugin.
- [Ghi compiler v1.0.0 or newer](https://github.com/arm092/ghi/releases) for build, run, formatting, diagnostics, and debugging actions.

GoLand 2025.1 bundles a Delve version whose Go version check rejects the Go 1.26 binaries required by Ghi. The plugin disables that check for its debug action; debugging was tested on GoLand 2025.1 and 2026.2.

## Install

The plugin has a [JetBrains Marketplace listing](https://plugins.jetbrains.com/plugin/34508-ghi). Versions become available there after Marketplace review.

To install directly, download the [v1.3.0 ZIP](https://github.com/arm092/ghi-goland/releases/download/v1.3.0/ghi-goland-1.3.0.zip) and use **Settings → Plugins → Install Plugin from Disk**. Configure the compiler executable and project directory under **Settings → Languages & Frameworks → Ghi**.

Use Ghi 1.1.0 or newer for the built-in `ghi.test` helpers and the Quality menu. With Ghi 1.0.0, use the native `go:testing` package.

## Ghi projects

A declaration at namespace scope is private by default. Only an explicit `public` makes it available to another namespace, even if its name starts with an uppercase letter. Parent and child namespaces are separate. Navigation, completion and auto-import follow this rule. Use `protected` only for class members.

Match the namespace to the directory. Use `main` at the project root and `app.users` in `app/users/`. Installed packages start with their registered namespace. Name source files in snake_case. Put each production type in its own file, such as `UserService` in `user_service.ghi`. Renaming a production type also renames its matching file. Keep free functions, constants and variables in separate files. The compiler checks these rules.

Under `tests/`, files may mix declarations and contain multiple types. Filename and namespace rules still apply. Use `import ghi.test` for completion of built-in test helpers such as `test.Equal`, `test.Request` and `test.NewFactory`. No package installation is needed.

## Quality

Open **Tools → Ghi → Quality**. Each action saves open documents and runs in the configured project directory. Review the diff with **Preview Fixes** before applying changes.

| Action | Command | Effect |
| --- | --- | --- |
| Lint Project | `ghi lint` | Report findings without applying fixes |
| Preview Fixes | `ghi fix --dry-run --diff` | Show proposed changes |
| Apply Fixes and Format | `ghi fix --diff` | Write safe edits and format files |
| Apply Fixes and Lint | `ghi quality --diff` | Write fixes and report remaining findings |

## Editor diagnostics and completion

Navigation and rename recognize typed catch variables, range bindings, multiple short declarations and named results. Completion includes inherited exception fields, `GoError.cause`, and `Make()` and `Many(n)` on values returned by `test.NewFactory`. Explicit `test.FixtureJSON[User]` calls expose members of `User`.

### Semantic analysis in 1.3.0

With **Ghi 1.5.0 or newer**, the plugin requests `ghi analyze --json --semantic --project DIR --stdin`. A snapshot combines the current document, other unsaved Ghi files and saved project sources. Test files use the compiler's test context. The editor validates source hashes and converts original UTF-8 byte ranges to UTF-16 editor positions, including files with CRLF.

- Go to Declaration and Find Usages use resolved symbol IDs. Go to Implementation follows inheritance, override and interface relationships.
- Completion reads visible symbols and receiver members at the cursor. Parameter hints use instantiated signatures and named argument bindings. Quick Documentation displays checked types from the current snapshot.
- Rename uses compiler edits for classes, methods and local variables. It checks the test context and maps file moves and exact references to IDE refactoring operations. Dependencies remain read-only.
- Incomplete code can provide a partial snapshot. An ambiguous compiler reference has no navigation target. The local model still handles missing source mappings, import suggestions and incomplete expressions.

### Earlier compilers and local analysis

While editing, the plugin builds PSI nodes for declarations, control statements and nested groups. It parses expression trees from the current buffer and resolves each name in its lexical scope. Member completion, navigation, rename and parameter hints share the resulting type information. Editor queries use the local model immediately. With earlier compilers, after a successful background check, the plugin also requests `ghi analyze --json --types` for the current buffer. It indexes the compiler's UTF-8 ranges in editor coordinates and uses exact matches for expression types. The plugin checks the filename, source hash, capabilities and diagnostics before accepting a report. Edits invalidate the index. Completion can reuse ranges in the unchanged prefix before GoLand's temporary identifier.

| Source | What the editor infers |
| --- | --- |
| `user, ok := lookup(id)` | Each declared result, including named results and generic substitutions |
| `users()[0].name`, `cache[key][0]` | Element types through calls, nested maps, slices, arrays and named collections |
| `for key, user := range cache` | Key and element types inside the loop body |
| `case user, open := <-incoming` | Receive type and boolean status within that select clause |
| `ok ? user : nil`, `match` | A common assignable type, including structural interfaces and optionality for nil |
| `first(users)` | Type parameters from argument types, including generic containers, maps and slices |
| `if user == nil { return }` | A non-null local after a guard, with invalidation on writes, address escape or capture |

A map lookup or channel receive can produce a missing class value. For example, `cache[key]` has type `?User` for a `map[string]User`, while the value variable in a range loop has type `User`. Completion offers the underlying members so code can be written before the nil check is complete. The compiler checks that each access is valid.

Ghi 1.1.0 exposes expression ranges through its CLI. Declarations, ambiguous references, partially typed code and expressions omitted by the compiler still depend on local resolution. When another project buffer has unsaved changes, the plugin suspends compiler type lookup. Rename can be unavailable for ambiguous structural method families.

The parser also accepts newer syntax, including `final`, `readonly`, fields promoted from constructor parameters, named arguments, generic methods, `?.`, `??` and `??=`. Running or checking those features requires a compiler that supports them.

On Ghi versions before 1.5, saved files use the compiler's project check. For an unsaved buffer, the plugin sends the editor text to `ghi check --stdin --filename` and leaves the file on disk untouched. The buffer must belong to an existing production `.ghi` file in the configured project; new files without a disk path and excluded test files are outside this mode. Diagnostics are discarded if the buffer changes while the check runs.

Editor error messages retain indented continuation lines such as `have` and `want` argument lists. Console links support both `file:line` and `file:line:column` locations, including Windows paths with spaces. The plugin converts the compiler's UTF-8 byte columns to editor positions, so diagnostics and console links point to the right place after Unicode text. Source coordinates and names are supplied by the configured compiler.

Plugin v0.1.4 handles the richer CLI diagnostics introduced in Ghi v0.2.6. Saved-file editor messages omit source excerpts and carets while retaining type mismatch explanations. The console displays the full compiler output. Unsaved-buffer checks use the compiler's plain overlay output.

With Ghi v0.2.10+, ternary expressions receive compiler diagnostics in the editor. For an unparenthesized nested ternary, the plugin also shows a parentheses hint in unsaved buffers; saved-file checks retain the compiler's richer hint. The IDE does not choose which branch to parenthesize because that would change the expression's meaning.

### Abstract and static members

The plugin recognizes `abstract class`, bodyless abstract method signatures, static methods and explicitly typed static fields. Class-qualified completion offers static members, including inherited members; instance completion offers instance members. Navigation follows inherited static members to their declaring class, and parameter hints substitute generic arguments. Static methods are excluded from instance override and structural-interface rename families. Abstract classes are omitted from `new` completion. The words `abstract` and `static` remain available as ordinary identifiers outside modifier positions.

### Expression type hover

Plugin v0.1.9 adds Quick Documentation for checked expression types with **Ghi 0.2.12 or newer**. Enable **Show quick documentation on hover** in GoLand to see types on mouse hover. The type comes from the compiler's original-source byte ranges; the plugin maps them to the current editor text. It shows the narrowest checked expression under the cursor and leaves unsupported or ambiguous expressions without a type.

With Ghi 0.2.13+, the compiler also reports types for complete calls, ternary and `match` expressions, and class method references. For a method of an instantiated generic class, hovering over its name can show the full parameter and result signature, including nullable types; hovering over the call's opening parenthesis shows its result type. The plugin displays these compiler-reported types without inferring a signature itself.

Type analysis runs in the background with a timeout and requires the configured project's Go toolchain and dependencies. An unsaved edit to the current existing production `.ghi` file is sent in memory without modifying the disk file. On compilers before 1.5, if another file in the project is unsaved, type hover is suppressed because the compiler would read an older version of that file from disk. Failed or outdated analysis does not produce a hover result. The type index is conservative: declarations, rewritten constructs and some first-line expressions may have no entry.

Plain `enum Direction { North, South, }` cases have the distinct `Direction` type. Explicit `string`, `int`, or `bool` backed enum cases use that backing type. The plugin highlights enum declarations and cases and supports case navigation and completion; the compiler checks invalid declarations and assignments to immutable cases.

## Debugging

Use **Debug Project** to build with Ghi source metadata and start GoLand's bundled Delve. Line breakpoints, stepping, receiver fields, inherited exception fields and caught exceptions are supported. Variables shadowed by the active binding are omitted, so repeated catch names show the current exception. Breakpoint conditions and expression evaluation are not supported yet; exceptions can be inspected at line breakpoints in throw and catch blocks.

The Request Journal integration check uses the actual HTTP service, a temporary SQLite database, GoLand's XDebugSession and real Delve. Verified with Ghi 0.2.6 on GoLand 2025.1.7.2 and 2026.2.3, it checks service arguments and receiver fields, step over, InvalidInput's inherited message/code and violations, NotFound's inherited message/code and stackTrace, and HTTP responses 201/422/404. It runs through the IntelliJ test framework; it does not verify the native IDE window layout or mouse interactions.

## Test coverage

With **Ghi 0.2.7 or newer**, use **Tools → Ghi → Test with Coverage**. The IDE saves open documents, runs the configured project's tests, and opens **Ghi Coverage** with covered/total statements and per-file percentages. Double-click a file to open it; **Clear coverage** removes the results and editor markers.

Green boxes mark executed statement starts; red boxes mark missed statement starts. Gutter bars are green for fully executed lines, red for missed lines and yellow for lines containing both. Several statements on one line count separately. This is statement coverage, not branch coverage; files without executable statements show `n/a`. Tests, runtime and dependency sources are excluded.

Results belong to the current IDE session. A new run or a source edit clears them. Failed, cancelled, superseded or source-changing runs do not publish results from an earlier profile. The IDE action runs once; use the compiler CLI for `--watch`.

Integration checks exercise the real compiler, successful/failed/cancelled runs, UTF-8 coordinates, per-file counts and editor markers through the IntelliJ test framework. They do not verify native window layout or mouse interactions.

## Race detection and benchmarks

With **Ghi 0.2.8 or newer**, use **Tools → Ghi → Test with Race Detection** to run `ghi test --race`, or **Tools → Ghi → Run Benchmarks** for native Go benchmark output. Configure the benchmark name regex, duration or iteration count (for example `1s` or `100x`), positive repetition count and optional allocation reporting in **Settings → Languages & Frameworks → Ghi**. The benchmark command passes `--bench`, `--benchtime`, `--count` and, when enabled, `--benchmem`. Each command opens a stoppable IDE console. Invalid settings are rejected before the process starts.

Race detection requires a Go installation with CGO and a supported C compiler. The plugin reports the compiler's error in the console when that toolchain is unavailable. Benchmark and race runs are separate from the coverage action; running them does not publish a coverage profile.

## Build and test

The repository includes a Gradle wrapper. Use a Java 21 runtime and run:

```sh
./gradlew test buildPlugin verifyPlugin
```

On Windows, use `gradlew.bat`. You can set `-PlocalIde=/path/to/GoLand` to build and verify against an installed IDE without downloading one. Compiler integration tests use `GHI_TEST_COMPILER` for the compiler executable, `GHI_TEST_GO_ROOT` for the Go installation, and `GOMODCACHE` for the Go module cache. Set `GHI_TEST_SEMANTIC` to a Ghi 1.5+ executable to run multi-buffer, navigation, completion and rename integration tests. Set GHI_TEST_FEATURE_COMPILER and GHI_TEST_HOVER_COMPILER to the same executable for abstract member and hover checks. To test range conversion against a compiler corpus, set `GHI_TEST_CORPUS` to a directory of projects. Each participating subdirectory contains `main.ghi` and `actual.json` produced by `ghi analyze --json --types --project <project> <project>/main.ghi` at that path.

Set `GHI_TEST_REQUEST_JOURNAL` to a Request Journal checkout with its Mojave dependencies installed to enable `testLiveRequestJournalDebugger`. The test copies the consumer into a temporary directory and runs there with free local ports and a separate database.

The installable ZIP is written to `build/distributions/`.

## License

MIT. See [LICENSE](LICENSE). The plugin archive also includes the license notice.
