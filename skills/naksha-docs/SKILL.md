---
name: naksha-docs
description: Update Naksha build, module, architecture, and usage documentation based on verified source and build configuration. Use when changing or reviewing Naksha documentation.
---

# Naksha documentation

Keep documentation aligned with the code and build configuration for the target Naksha version.

## Workflow

1. Confirm the target version or branch (for example, v2 or v3). Do not change v1 branches.
2. Identify the documentation affected by the change: root README, module README, architecture documentation, or usage guides.
3. Verify every technical claim against the relevant source, build files, Gradle wrapper, tests, or runnable examples. Do not rely on outdated documentation alone.
4. Update the smallest relevant set of documents. Prefer linking to canonical documentation over copying the same instructions in multiple places.
5. Check that the instructions are usable by someone new to the project. Include prerequisites, commands, expected outcomes, and troubleshooting notes when they are verified.
6. Summarize what was verified and identify any details that could not be confirmed.

## Module README contents

When creating or substantially updating a module README, cover the relevant sections:

- Purpose and responsibilities
- Dependencies and relationship to other modules
- Important public types or APIs
- How to build and test the module
- Examples of use, if verified
- Known limitations or pitfalls

Do not add sections that would be empty or speculative.

## Architecture documentation

When updating the architecture guide:

- Compare its module list and relationships with the current project structure and build configuration.
- Remove stale entries or mark unresolved information clearly.
- Include current modules and describe their relationships only when supported by the code or build files.

## Build and usage instructions

- Check toolchain versions and build commands against the Gradle wrapper and project build configuration.
- Distinguish the JDK used to run Gradle from JVM targets configured for individual modules.
- Verify run examples against an actual application entry point or documented runnable task.
- Never present an unverified command, version, or expected output as fact.

## Boundaries

- Do not change application code as part of a documentation-only task unless requested.
- Do not modify v1 branches.
- Do not invent module ownership, API behavior, or build requirements. Flag uncertainty for confirmation.
- Do not add additional and unnecessary md files.
