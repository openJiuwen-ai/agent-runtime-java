# Checking specification references

> Source · openJiuwen contributors, [agent-runtime-java](https://gitcode.com/openJiuwen/agent-runtime-java/tree/dd1d4de96cbae4221bc772d572985b304cf85622), GitCode, 2026 (code repository). Layout adapted from [agent-core-java](https://gitcode.com/openJiuwen/agent-core-java/tree/05258711e55872ab90a31bece3f782298c81c8f3/.agents), openJiuwen contributors, GitCode, 2026 (code repository).

Run the [source file](../scripts/CheckSpecs.java) from the repository root with JDK 17. It reads the [specification index](../../../agent-docs/specs/INDEX.md) and the pages under that directory.

```sh
java .agents/skills/jw-design/scripts/CheckSpecs.java
```

The check compares the visible `S_*.md` pages with their relative index links. Each page must have a matching plain `id` line. It compares unquoted Java path list entries in the header with relative inline Markdown links in the body, then checks that the targets exist. Use the [metadata conventions](../references/document-metadata.md) for new entries.

## Regression cases

Try one change at a time in a disposable copy. Keep the actual working tree intact.

| Fixture | Expected result |
| --- | --- |
| Unmodified checkout | Exit zero with no output. |
| Remove every index link for a page | Nonzero exit and the missing page path. |
| Point an index entry at a nonexistent page | Nonzero exit and a stale link diagnostic. |
| Change a page ID without renaming the file | Nonzero exit and a mismatched ID diagnostic. |
| Rename a Java file in the header alone | Nonzero exit with a missing or undeclared path. |

Validation failures raise one `IllegalStateException` listing all detected issues. This lets a Java caller handle the failure and gives the command-line launcher a nonzero exit status.

## Limits

This lightweight check recognizes the repository's formatting conventions. It does not parse arbitrary Markdown or YAML, verify method names or execute JUnit. It reads only `S_*.md` pages; feature and fix records are not covered. A test method quoted in a page must be confirmed against the test file by reading it. Follow the [testing guide](../../jw-testing/SKILL.md) to check actual behavior.
