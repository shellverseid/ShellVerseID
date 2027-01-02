// ShellVerse long-term memory MCP server.
// Forwards tool calls to the app's memory store through the loopback
// bridge; the URL and token arrive via environment from the app process.
const readline = require('node:readline');

const bridgeUrl = process.env.MH_MEMORY_URL;
const bridgeToken = process.env.MH_MEMORY_TOKEN;

const tools = [
  {
    name: 'memory_save',
    description: 'MANDATORY when the user asks you to remember, note, or save something, and whenever they state a durable preference, fact, or decision: call this BEFORE answering, and only claim it is saved after this tool succeeds. Save one durable fact, preference, or decision to long-term memory so future conversations remember it. Save things like user preferences, project decisions, and stable facts. Never save API keys, passwords, tokens, or other credentials; they are refused. Keep each memory short and self-contained.',
    inputSchema: {
      type: 'object',
      properties: {
        text: { type: 'string', description: 'The fact, preference, or decision to remember, in one or two sentences.' },
        scope: {
          type: 'string',
          enum: ['project', 'global'],
          description: 'project = only this project (default). global = about the user, applies to every project.',
        },
      },
      required: ['text'],
    },
  },
  {
    name: 'memory_search',
    description: 'Search long-term memory (global plus this project) for entries matching keywords. Use when the user refers to something from an earlier conversation or before assuming a preference.',
    inputSchema: {
      type: 'object',
      properties: {
        query: { type: 'string', description: 'Keywords to search for.' },
        limit: { type: 'integer', description: 'Maximum entries to return (1-50, default 10).' },
      },
      required: ['query'],
    },
  },
  {
    name: 'memory_list',
    description: 'List the most recently updated long-term memories visible from this project (global plus project scope), with their ids.',
    inputSchema: {
      type: 'object',
      properties: {
        limit: { type: 'integer', description: 'Maximum entries to return (1-100, default 50).' },
      },
    },
  },
  {
    name: 'memory_update',
    description: 'Replace the text of an existing memory by id, for example when a preference or decision changes. Find the id with memory_search or memory_list first.',
    inputSchema: {
      type: 'object',
      properties: {
        id: { type: 'string', description: 'The memory id to update.' },
        text: { type: 'string', description: 'The new text for this memory.' },
      },
      required: ['id', 'text'],
    },
  },
  {
    name: 'memory_delete',
    description: 'Delete a memory by id when it is wrong or no longer true. Find the id with memory_search or memory_list first.',
    inputSchema: {
      type: 'object',
      properties: {
        id: { type: 'string', description: 'The memory id to delete.' },
      },
      required: ['id'],
    },
  },
  {
    name: 'reminder_set',
    description: 'MANDATORY when the user asks to be reminded about something at a time (ingetin gua, remind me): call this BEFORE answering and only confirm after it succeeds. Creates a phone notification reminder that fires even when the app is closed. Give at as ISO local time in the phone timezone (e.g. 2027-01-03T07:00) computed from the current date/time in the conversation, or in_minutes for relative reminders. repeat: none (default), daily, or weekly.',
    inputSchema: {
      type: 'object',
      properties: {
        text: { type: 'string', description: 'What to remind the user about.' },
        at: { type: 'string', description: 'ISO local date-time, e.g. 2027-01-03T07:00.' },
        in_minutes: { type: 'integer', description: 'Relative reminder: minutes from now. Use instead of at.' },
        repeat: { type: 'string', enum: ['none', 'daily', 'weekly'] },
      },
      required: ['text'],
    },
  },
  {
    name: 'reminder_list',
    description: 'List upcoming reminders with their ids, times, and repeat setting.',
    inputSchema: { type: 'object', properties: {} },
  },
  {
    name: 'reminder_cancel',
    description: 'Cancel a reminder by id. Find the id with reminder_list first.',
    inputSchema: {
      type: 'object',
      properties: { id: { type: 'string', description: 'The reminder id to cancel.' } },
      required: ['id'],
    },
  },
];


const actions = {
  memory_save: args => ({ action: 'save', text: args.text || '', scope: args.scope || 'project' }),
  memory_search: args => ({ action: 'search', query: args.query || '', limit: args.limit }),
  memory_list: args => ({ action: 'list', limit: args.limit }),
  memory_update: args => ({ action: 'update', id: args.id || '', text: args.text || '' }),
  memory_delete: args => ({ action: 'delete', id: args.id || '' }),
  reminder_set: args => ({ action: 'reminder_set', text: args.text || '', at: args.at || '', in_minutes: args.in_minutes || 0, repeat: args.repeat || 'none' }),
  reminder_list: () => ({ action: 'reminder_list' }),
  reminder_cancel: args => ({ action: 'reminder_cancel', id: args.id || '' }),
};

const reply = value => process.stdout.write(JSON.stringify(value) + '\n');
const fail = (id, message) => reply({ jsonrpc: '2.0', id, error: { code: -32602, message } });

function formatEntry(entry) {
  return '- [' + entry.scope + '] ' + entry.text + ' (id: ' + entry.id + ')';
}

async function callMemory(id, name, args) {
  if (!bridgeUrl || !bridgeToken) return fail(id, 'The memory bridge is not configured.');
  let response;
  try {
    response = await fetch(bridgeUrl + '/memory', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'X-Memory-Token': bridgeToken },
      body: JSON.stringify(actions[name](args || {})),
      signal: AbortSignal.timeout(30000),
    });
  } catch (error) {
    return fail(id, 'The memory bridge did not answer: ' + error.message);
  }
  const result = await response.json().catch(() => null);
  if (!result) return fail(id, 'The memory store returned an unreadable response.');
  if (result.error) return fail(id, result.error);
  let text;
  if (result.reminder) text = 'Reminder set for ' + result.reminder.at + ' (' + result.reminder.repeat + '): ' + result.reminder.text + (result.exact ? '' : ' Note: Android may deliver it a few minutes late because exact alarms are not permitted.');
  else if (Array.isArray(result.reminders)) {
    text = result.reminders.length
      ? result.reminders.map(r => '- ' + r.at + ' (' + r.repeat + ') ' + r.text + ' (id: ' + r.id + ')').join('\n')
      : 'No upcoming reminders.';
  }
  else if (result.saved) text = 'Saved to ' + result.saved.scope + ' memory: ' + result.saved.text;
  else if (result.updated) text = 'Updated memory: ' + result.updated.text;
  else if (typeof result.deleted === 'boolean') {
    text = result.deleted ? 'Memory deleted.' : 'No visible memory with that id.';
  } else if (Array.isArray(result.entries)) {
    text = result.entries.length
      ? result.entries.map(formatEntry).join('\n')
      : 'No matching memories.';
  } else text = 'Done.';
  reply({ jsonrpc: '2.0', id, result: { content: [{ type: 'text', text }] } });
}

readline.createInterface({ input: process.stdin }).on('line', line => {
  let message;
  try {
    message = JSON.parse(line);
  } catch {
    return;
  }
  const { id, method, params } = message;
  if (method === 'initialize') {
    reply({
      jsonrpc: '2.0', id,
      result: {
        protocolVersion: params?.protocolVersion || '2024-11-05',
        capabilities: { tools: {} },
        serverInfo: { name: 'shellverse-memory', version: '1.0.0' },
      },
    });
  } else if (method === 'ping') {
    reply({ jsonrpc: '2.0', id, result: {} });
  } else if (method === 'tools/list') {
    reply({ jsonrpc: '2.0', id, result: { tools } });
  } else if (method === 'tools/call') {
    const name = params?.name;
    if (!actions[name]) return fail(id, 'Unknown memory tool: ' + name);
    callMemory(id, name, params?.arguments);
  } else if (id != null && method && !method.startsWith('notifications/')) {
    fail(id, 'Unsupported MCP operation: ' + method);
  }
});
