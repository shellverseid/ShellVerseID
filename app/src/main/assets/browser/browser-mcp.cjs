// ShellVerseID lightweight browser MCP server.
// Forwards tool calls to the app's offscreen WebView through the loopback
// bridge; the URL and token arrive via environment from the app process.
const readline = require('node:readline');

const bridgeUrl = process.env.MH_BROWSER_URL;
const bridgeToken = process.env.MH_BROWSER_TOKEN;

const tools = [
  {
    name: 'browser_open',
    description: 'Open a web page in the built-in lightweight browser and return its title, URL, visible text, and links. Use this to browse the internet, read documentation, or check a website.',
    inputSchema: {
      type: 'object',
      properties: { url: { type: 'string', description: 'The http or https URL to open.' } },
      required: ['url'],
    },
  },
  {
    name: 'browser_read',
    description: 'Read the current page again (title, URL, visible text, links) without reloading. Use after waiting for content or to get more text.',
    inputSchema: {
      type: 'object',
      properties: { maxChars: { type: 'integer', description: 'Maximum characters of page text to return (500-30000, default 12000).' } },
    },
  },
  {
    name: 'browser_click',
    description: 'Click a link or button on the current page by its visible text or a CSS selector, then return the resulting page.',
    inputSchema: {
      type: 'object',
      properties: {
        text: { type: 'string', description: 'Visible text of the link or button to click.' },
        selector: { type: 'string', description: 'CSS selector of the element to click.' },
      },
    },
  },
  {
    name: 'browser_fill',
    description: 'Fill a form field on the current page, found by CSS selector or by label/placeholder/name. Set submit to true to submit the form (for example a search box) and return the resulting page.',
    inputSchema: {
      type: 'object',
      properties: {
        selector: { type: 'string', description: 'CSS selector of the input field.' },
        label: { type: 'string', description: 'Label, placeholder, name, or id hint of the field.' },
        text: { type: 'string', description: 'Text to type into the field.' },
        submit: { type: 'boolean', description: 'Submit the form after filling.' },
      },
      required: ['text'],
    },
  },
  {
    name: 'browser_screenshot',
    description: 'Take a screenshot of the current page in the built-in browser.',
    inputSchema: { type: 'object', properties: {} },
  },
];

const actions = {
  browser_open: args => ({ action: 'open', url: args.url }),
  browser_read: args => ({ action: 'read', maxChars: args.maxChars }),
  browser_click: args => ({ action: 'click', text: args.text || '', selector: args.selector || '' }),
  browser_fill: args => ({
    action: 'fill', selector: args.selector || '', label: args.label || '',
    text: args.text || '', submit: !!args.submit,
  }),
  browser_screenshot: () => ({ action: 'screenshot' }),
};

const reply = value => process.stdout.write(JSON.stringify(value) + '\n');
const fail = (id, message) => reply({ jsonrpc: '2.0', id, error: { code: -32602, message } });

async function callBrowser(id, name, args) {
  if (!bridgeUrl || !bridgeToken) return fail(id, 'The browser bridge is not configured.');
  let response;
  try {
    response = await fetch(bridgeUrl + '/browser', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'X-Browser-Token': bridgeToken },
      body: JSON.stringify(actions[name](args || {})),
      signal: AbortSignal.timeout(95000),
    });
  } catch (error) {
    return fail(id, 'The browser bridge did not answer: ' + error.message);
  }
  const result = await response.json().catch(() => null);
  if (!result) return fail(id, 'The browser returned an unreadable response.');
  if (result.error) return fail(id, result.error);
  if (name === 'browser_screenshot' && result.imageBase64) {
    return reply({
      jsonrpc: '2.0', id,
      result: {
        content: [
          { type: 'image', data: result.imageBase64, mimeType: result.mimeType || 'image/jpeg' },
          { type: 'text', text: 'Screenshot of ' + (result.url || 'the current page') },
        ],
      },
    });
  }
  const lines = [];
  if (result.title) lines.push('Title: ' + result.title);
  if (result.url) lines.push('URL: ' + result.url);
  if (result.clicked) lines.push('Clicked: ' + result.clicked);
  if (result.filled) lines.push('Filled: ' + result.filled);
  if (result.loadError) lines.push('Load error: ' + result.loadError);
  if (result.text) lines.push('', result.text);
  if (Array.isArray(result.links) && result.links.length) {
    lines.push('', 'Links:', ...result.links.slice(0, 40));
  }
  reply({ jsonrpc: '2.0', id, result: { content: [{ type: 'text', text: lines.join('\n') || 'Done.' }] } });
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
        serverInfo: { name: 'shellverse-browser', version: '1.0.0' },
      },
    });
  } else if (method === 'ping') {
    reply({ jsonrpc: '2.0', id, result: {} });
  } else if (method === 'tools/list') {
    reply({ jsonrpc: '2.0', id, result: { tools } });
  } else if (method === 'tools/call') {
    const name = params?.name;
    if (!actions[name]) return fail(id, 'Unknown browser tool: ' + name);
    callBrowser(id, name, params?.arguments);
  } else if (id != null && method && !method.startsWith('notifications/')) {
    fail(id, 'Unsupported MCP operation: ' + method);
  }
});
