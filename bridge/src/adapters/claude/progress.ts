/**
 * Plan progress ("3/7") from Claude's task tools: the TodoWrite list, or the TaskCreate /
 * TaskUpdate / TaskList family newer Claude Code versions use. Fed tool calls and results in order.
 */
import type { SessionProgress, TodoStatus } from '../../protocol.js';
import { isRecord, oneLine, str, text } from './util.js';

interface Task {
  subject: string;
  status: TodoStatus;
  activeForm?: string;
}

const MAX_TASKS = 200;

function todoStatus(v: unknown): TodoStatus | undefined {
  return v === 'pending' || v === 'in_progress' || v === 'completed' ? v : undefined;
}

export class ProgressTracker {
  private todos: Task[] | undefined;
  private readonly tasks = new Map<string, Task>();
  private readonly creates = new Map<string, Task>();
  private source: 'todo' | 'task' | undefined;

  onToolUse(name: string, toolUseId: string | undefined, input: unknown): void {
    if (!isRecord(input)) return;
    switch (name) {
      case 'TodoWrite': {
        if (!Array.isArray(input.todos)) return;
        this.todos = input.todos.filter(isRecord).slice(0, MAX_TASKS).map((t) => ({
          subject: text(t.content) ?? text(t.activeForm) ?? '',
          status: todoStatus(t.status) ?? 'pending',
          ...(text(t.activeForm) ? { activeForm: String(t.activeForm) } : {}),
        }));
        this.source = 'todo';
        return;
      }
      case 'TaskCreate': {
        const subject = text(input.subject);
        if (!subject || !toolUseId) return;
        this.creates.set(toolUseId, { subject, status: 'pending', ...(text(input.activeForm) ? { activeForm: String(input.activeForm) } : {}) });
        if (this.creates.size > MAX_TASKS) {
          const first = this.creates.keys().next().value;
          if (first !== undefined) this.creates.delete(first);
        }
        return;
      }
      case 'TaskUpdate': {
        const id = str(input.taskId);
        if (!id) return;
        if (input.status === 'deleted') {
          this.tasks.delete(id);
          return;
        }
        const t = this.tasks.get(id);
        if (!t) return;
        const status = todoStatus(input.status);
        if (status) t.status = status;
        if (text(input.subject)) t.subject = String(input.subject);
        if (text(input.activeForm)) t.activeForm = String(input.activeForm);
        this.source = 'task';
        return;
      }
      default:
        return;
    }
  }

  /** `structured` is the tool's structured result (toolUseResult / tool_use_result) when known. */
  onToolResult(name: string, toolUseId: string | undefined, structured: unknown, resultText: string | undefined, isError: boolean): void {
    if (isError) {
      if (toolUseId) this.creates.delete(toolUseId);
      return;
    }
    if (name === 'TaskCreate' && toolUseId) {
      const pending = this.creates.get(toolUseId);
      this.creates.delete(toolUseId);
      if (!pending) return;
      const id =
        (isRecord(structured) && isRecord(structured.task) ? str(structured.task.id) : undefined) ??
        /Task #?(\w[\w-]*) created/i.exec(resultText ?? '')?.[1];
      if (!id) return;
      this.tasks.set(id, pending);
      if (this.tasks.size > MAX_TASKS) {
        const first = this.tasks.keys().next().value;
        if (first !== undefined) this.tasks.delete(first);
      }
      this.source = 'task';
    } else if (name === 'TaskList' && isRecord(structured) && Array.isArray(structured.tasks)) {
      const prev = new Map(this.tasks);
      this.tasks.clear();
      for (const t of structured.tasks.filter(isRecord).slice(0, MAX_TASKS)) {
        const id = str(t.id);
        const subject = text(t.subject);
        if (!id || !subject) continue;
        const activeForm = prev.get(id)?.activeForm;
        this.tasks.set(id, { subject, status: todoStatus(t.status) ?? 'pending', ...(activeForm ? { activeForm } : {}) });
      }
      this.source = 'task';
    }
  }

  progress(): SessionProgress | undefined {
    const list = this.source === 'todo' ? this.todos : this.source === 'task' ? [...this.tasks.values()] : undefined;
    if (!list?.length) return undefined;
    const done = list.filter((t) => t.status === 'completed').length;
    const current = list.find((t) => t.status === 'in_progress');
    const label = current ? (current.activeForm ?? current.subject) : undefined;
    return { done, total: list.length, ...(label ? { current: oneLine(label, 200) } : {}) };
  }
}
