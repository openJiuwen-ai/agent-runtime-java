---
name: workswarm-builtin
description: Create a new skill or edit an existing skill. Use when the user asks to create, write, change or improve a skill, or when the request context has the scene create_skill or edit_skill.
---

# Create or edit a skill

A skill is a directory with a `SKILL.md` file. It teaches the agent how to do one kind of task.
You write a draft, package it and send the package. The user saves it with a click.

When the request names an output directory and says that the system installs the result, follow only the last section,
"When the system installs the result". Otherwise continue here.

Talk to the user in the user's language. Follow the steps in order. The task is finished only after step 6.

## 1. Know what to build

You need two facts: what the skill does, and when it is used.

- Both are clear from the conversation: continue without questions.
- One is missing: ask for it in one short message and wait for the answer. Do not ask about anything else. Choose
  sensible defaults for the rest and name them at the end.

Only single skills with text files are supported. For a team skill or a multimodal skill, say so and offer a single
skill instead.

## 2. Choose the name

Use lower-case letters, digits and single hyphens, at most 64 characters, for example `weekly-report`.
Do not use the name `workswarm-builtin`.

When you edit a skill, keep its name exactly. If the old name breaks the rule above, for example because it has capital
letters, spaces or Chinese characters, choose a name that follows the rule. Then tell the user that Save adds a second
skill and that the old one can be deleted on the Skills page.

## 3. Read the old version (only when editing)

1. Call `skill_tool` with `skill_name` set to the skill to edit.
2. The package replaces the whole skill. With `skill_tool` and `relative_path`, also read `skill_display.md` and every
   file that `SKILL.md` mentions, and write them into the draft. A missing `skill_display.md` is no problem.
3. Files that are not text, such as images, cannot be read. When the skill has any, tell the user that they would be
   lost, and wait for an answer.

## 4. Write the draft

Write with `write_file`, always below `skill-drafts/<name>/` in the workspace. Use relative paths.
Never write to a directory named `skills` or to any other place where skills are installed.

`skill-drafts/<name>/SKILL.md`:

```markdown
---
name: weekly-report
description: Writes a weekly report from notes. Use when the user asks for a weekly report or a summary of the week.
---

# Weekly report

1. Collect the notes of the week. Ask for them when there are none.
2. Group them into Done, Next and Risks.
3. Write at most five short points per group.

## Example

Done: Released version 2.1.
```

Rules for the header:

- `name` equals the directory name.
- `description` is one line. It says what the skill does and when to use it, because the agent chooses a skill by this
  line alone. It has at most 1024 characters. Do not use a colon, quotation marks or angle brackets in it.

Rules for the text:

- Write instructions to the agent: numbered steps, the expected output and one example.
- Leave out what every agent knows. Stay below 300 lines.
- Put long reference material into `skill-drafts/<name>/references/<topic>.md` and say in `SKILL.md` when to read it.
- Do not add scripts that the skill must run: files of an installed skill can be read but not executed. Describe the
  steps, or give the code as text that the agent writes into the workspace first.
- Do not write passwords, keys or tokens into a skill.

`skill-drafts/<name>/skill_display.md`, four short texts for the user interface:

```markdown
---
display_name_zh: 周报助手
description_zh: 根据笔记撰写周报。
display_name_en: Weekly Report
description_en: Writes a weekly report from notes.
---
```

## 5. Package

Call `package_skill` with the directory `skill-drafts/<name>`.
When it reports an error, correct the draft and call it again. Do not build the package in any other way.

## 6. Deliver

1. Call `send_file_to_user` with the absolute path that `package_skill` returned.
2. Tell the user in two or three sentences what the skill does and to click **Save** on the file card. The skill can be
   used from the next message on.
3. Do not say that the skill is installed. Only the click installs it.

When the user asks for changes, edit the draft and repeat steps 5 and 6.

## When the system installs the result

Nobody reads your messages and nobody can answer a question or approve a tool call. Do these steps without asking.

1. Read the material the request names: a file with `read_file`, a link with `web_fetch_webpage`. When it cannot be
   read, write nothing and stop. Do not invent its content.
2. Choose the name by step 2, unless the request gives one. Do not use a name the request lists as taken.
3. Write the files of step 4 with `write_file` into the output directory of the request instead of `skill-drafts/`:
   `<output directory>/<name>/SKILL.md`, `skill_display.md` and `references/` when needed. The rules of step 4 apply.
4. Check with `list_files` that the output directory holds exactly one skill, then stop.

Do not call `package_skill` or `send_file_to_user`, do not run commands, and do not write anywhere else.
