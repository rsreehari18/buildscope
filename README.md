# BuildScope

[**Explore the interactive report →**](https://rsreehari18.github.io/buildscope/) · [Java source](BuildScope.java) · [Graph tests](BuildScopeTest.java) · [CI](https://github.com/rsreehari18/buildscope/actions)

A change to inventory lands in a repository with 12 modules. Which CI jobs should run, which can reuse cached work, and which chain of jobs controls the finish time?

BuildScope is a dependency-free Java 17 CLI. It turns a Git diff and a small dependency manifest into an offline HTML plan. Expand any row to see its prerequisites, selection reason and time window.

## Inventory example

```mermaid
flowchart LR
  inventory --> cart --> checkout --> web
  inventory --> catalog --> web
  catalog --> admin
  checkout --> receipt
  classDef longest fill:#873319,color:white
  class inventory,cart,checkout,web longest
```

The example selects **7 of 12 modules**. With unlimited workers, inventory → cart → checkout → web takes 18 + 15 + 24 + 16 = **73 seconds**. The seven jobs consume 107 worker-seconds in total. All durations are synthetic inputs. Real runner limits, setup costs and cache misses can extend the build.

## Try the sample

Use Java 17+ and run from the project directory.

```sh
java BuildScope.java example.tsv --paths svc/inventory/Stock.java > report.html
```

Open `report.html` locally. To test conservative fallback, replace the path with `settings.gradle`.

## Use a Git repository

Copy the Java file to your repository root and create a manifest modelled on [example.tsv](example.tsv). Each whitespace-delimited row contains a unique name, unique repository-relative directory, positive integer seconds and zero or more prerequisite names. Paths use forward slashes. Directory names cannot contain spaces, but changed filenames can.

```sh
java BuildScope.java modules.tsv --since HEAD~1 > report.html
```

The command compares committed snapshots only. Use a single local commit or ref that exists in your checkout. Run from the root with the manifest describing HEAD. Keep global config and the manifest outside module directories so edits trigger a full run. Git failures, dependency cycles and missing prerequisites stop the tool with an error. Treat errors as a full-build signal in CI.

## How it works

1. Read both sides of renames with a NUL-delimited Git diff and match the deepest owning directory. An unowned path selects everything.
2. Follow reverse dependencies with multi-source breadth-first search. Each selected module gets one shortest explanation. A shared consumer runs once.
3. Topologically sort with Kahn's algorithm. Compute earliest finish times using the maximum finish of the selected prerequisites, then follow predecessor links back from the last job.

Traversal is O(V + E) after graph construction, with O(V + E) memory. Sorting the selected rows adds O(K log K). Tree-based lookups and directory matching add overhead. The plan assumes correct dependency metadata and cached outputs for unaffected modules. No tests are executed by the planner itself.

## Verification

```sh
javac -encoding UTF-8 BuildScope.java BuildScopeTest.java
java BuildScopeTest
```

The suite checks 500 seeded random graphs against a fixed-point reference, creates an isolated Git repository to verify cross-directory renames, and covers cycles, nested ownership, HTML escaping and missing paths. CI regenerates the published report and checks it byte for byte.

Related reading · [How Nx identifies affected tasks](https://nx.dev/docs/features/ci-features/affected)
