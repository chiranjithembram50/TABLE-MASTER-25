/**
 * A minimal DOM stub, just large enough to import and exercise `site.js` in
 * Node. It exists so the rendering pipeline (element creation, form fields,
 * visibility toggles, buttons, URL scrubbing) is covered by automated tests
 * instead of only by manual browser checks.
 */

const registry = new Map();

class StubNode {
  constructor(tagName) {
    this.tagName = String(tagName).toUpperCase();
    this.nodeType = 1;
    this.children = [];
    this.attributes = {};
    this.listeners = {};
    this.dataset = {};
    this.className = '';
    this.innerHTML = '';
    this._text = '';
    this.value = '';
    this.type = '';
    this.focused = false;
    this.parentNode = null;
  }

  /** Test helper: set a value the way a player typing would, firing the `input` event. */
  typeValue(value) {
    this.value = String(value);
    return this.dispatch('input');
  }

  setAttribute(name, value) {
    this.attributes[name] = String(value);
    if (name === 'id') registry.set(String(value), this);
    if (name === 'value') this.value = String(value);
    if (name === 'type') this.type = String(value);
  }

  removeAttribute(name) {
    delete this.attributes[name];
    if (name === 'value') this.value = '';
    if (name === 'type') this.type = '';
  }

  getAttribute(name) {
    return Object.prototype.hasOwnProperty.call(this.attributes, name) ? this.attributes[name] : null;
  }

  /**
   * The <form> this element belongs to: through its `form` attribute first, otherwise through the
   * DOM tree. Browsers resolve it exactly this way, and a submit button that resolves to nothing is
   * inert - which is the bug this stub previously hid by dispatching `submit` on the form directly.
   */
  associatedForm() {
    const id = this.getAttribute('form');
    if (id) return registry.get(id) || null;
    let node = this.parentNode || null;
    while (node) {
      if ((node.tagName || '').toUpperCase() === 'FORM') return node;
      node = node.parentNode || null;
    }
    return null;
  }

  /**
   * Test helper that behaves like a real browser click.
   * A disabled button does nothing. A button with its own click listener runs it. A `type="submit"`
   * button submits the form it is associated with, and if it is associated with no form the click
   * does nothing at all - no event, no handler, no request.
   */
  click() {
    if (this.getAttribute('disabled') !== null) return { clicked: false, submitted: false, reason: 'disabled' };
    const handlers = this.listeners.click || [];
    for (const handler of handlers) handler({ currentTarget: this, preventDefault() {} });
    if (handlers.length > 0) return { clicked: true, submitted: false, reason: 'click-handler' };
    if ((this.getAttribute('type') || '').toLowerCase() === 'submit') {
      const form = this.associatedForm();
      if (!form) return { clicked: true, submitted: false, reason: 'no-associated-form' };
      const dispatched = form.dispatch('submit');
      return {
        clicked: true,
        submitted: dispatched > 0,
        reason: dispatched > 0 ? 'submitted' : 'form-has-no-submit-listener',
      };
    }
    return { clicked: true, submitted: false, reason: 'plain-button' };
  }

  addEventListener(type, handler) {
    if (!this.listeners[type]) this.listeners[type] = [];
    this.listeners[type].push(handler);
  }

  /** Test helper: fire a listener with a minimal event object. */
  dispatch(type, event = {}) {
    const handlers = this.listeners[type] || [];
    for (const handler of handlers) handler({ currentTarget: this, preventDefault() {}, ...event });
    return handlers.length;
  }

  append(...kids) {
    for (const kid of kids) {
      if (kid === null || kid === undefined) continue;
      kid.parentNode = this;
      this.children.push(kid);
    }
  }

  replaceChildren(...kids) {
    this.children = kids.filter((kid) => kid !== null && kid !== undefined);
    for (const kid of this.children) kid.parentNode = this;
  }

  focus() {
    this.focused = true;
  }

  /**
   * A real HTMLButtonElement reflects its `disabled` property to the attribute, and it is the
   * ATTRIBUTE (its presence, not its value) that decides whether a click does anything. Without
   * this reflection a stub would happily "click" a button the browser would ignore, or ignore one
   * the browser would click - either way the test would be lying.
   */
  get disabled() {
    return this.getAttribute('disabled') !== null;
  }

  set disabled(value) {
    if (value) this.setAttribute('disabled', '');
    else this.removeAttribute('disabled');
  }

  get textContent() {
    if (this._text) return this._text;
    return this.children.map((child) => child.textContent || '').join('');
  }

  set textContent(value) {
    this._text = String(value);
    this.children = [];
  }
}

function textNode(value) {
  return { nodeType: 3, textContent: String(value), children: [] };
}

function collect(node, out) {
  if (!node) return out;
  if (node.nodeType === 3) {
    if (node.textContent) out.texts.push(node.textContent);
    return out;
  }
  const tag = (node.tagName || '').toLowerCase();
  if (node._text) out.texts.push(node._text);
  if (node.innerHTML) out.html.push(node.innerHTML);
  const klass = node.className || (node.getAttribute && node.getAttribute('class')) || '';
  if (klass === 'field__error') out.errors.push(node.textContent.trim());
  if (klass === 'field__match') out.matchText = node.textContent.trim();
  if (tag === 'button') {
    out.buttons.push({
      label: node.textContent.trim(),
      type: node.getAttribute('type') || '',
      disabled: node.getAttribute('disabled') !== null,
      action: node.getAttribute('data-action') || '',
      form: node.getAttribute('form') || '',
      title: node.getAttribute('title') || '',
      ariaDisabled: node.getAttribute('aria-disabled') || '',
      associatedForm: Boolean(node.associatedForm && node.associatedForm()),
    });
  }
  if (tag === 'a') out.links.push({ href: node.getAttribute('href') || '', label: node.textContent.trim() });
  if (tag === 'input') {
    out.inputs.push({
      id: node.getAttribute('id') || '',
      type: node.getAttribute('type') || '',
      value: node.getAttribute('value') || '',
      liveValue: node.value || '',
      ariaInvalid: node.getAttribute('aria-invalid') || '',
      fieldClass: (node.parentNode && node.parentNode.parentNode && node.parentNode.parentNode.className) || '',
    });
  }
  if (tag === 'form') out.forms.push({ id: node.getAttribute('id') || '', submitListeners: (node.listeners.submit || []).length });

  for (const child of node.children || []) collect(child, out);
  return out;
}

/**
 * Installs `window`, `document` and a recording `fetch` stub for the given URL.
 *
 * The fetch stub matters now that `web/config.js` holds a real project: without
 * it, rendering a callback page in a test would send a genuine HTTPS request to
 * the live Supabase project. Tests must never touch the network, so every call
 * is recorded and answered locally (401 by default). Pass `options.respond` to
 * answer differently, e.g. `() => ({ status: 200, body: { ... } })`.
 *
 * @returns {{ view: StubNode, replaceStateCalls: string[], storage: Map, fetchCalls: object[], dump: Function }}
 */
export function installDom(href = 'https://tablemaster25.example.com/', options = {}) {
  registry.clear();
  const replaceStateCalls = [];
  const storage = new Map(options.initialStorage || []);
  const reloads = [];
  const fetchCalls = [];

  const respond =
    options.respond ||
    (() => ({
      status: 401,
      body: { error_code: 'session_not_found', error_description: 'stubbed response: tests make no network calls' },
    }));

  globalThis.fetch = async (url, init = {}) => {
    const call = {
      url: String(url),
      method: String(init.method || 'GET'),
      headers: { ...(init.headers || {}) },
      body: init.body === undefined ? null : String(init.body),
    };
    fetchCalls.push(call);
    const answer = respond(call) || {};
    const status = Number(answer.status) || 0;
    const text = typeof answer.body === 'string' ? answer.body : JSON.stringify(answer.body ?? {});
    return { ok: status >= 200 && status < 300, status, text: async () => text };
  };

  const view = new StubNode('section');
  view.setAttribute('id', 'view');
  const boot = new StubNode('div');
  boot.setAttribute('id', 'boot');
  view.append(boot);

  const document = {
    title: '',
    createElement: (tag) => new StubNode(tag),
    createTextNode: textNode,
    getElementById: (id) => registry.get(String(id)) || null,
    body: new StubNode('body'),
  };

  const parsed = new URL(href);
  const window = {
    location: {
      href,
      search: parsed.search,
      hash: parsed.hash,
      origin: parsed.origin,
      pathname: parsed.pathname,
      reload: () => reloads.push(href),
    },
    history: {
      replaceState: (_state, _title, url) => replaceStateCalls.push(String(url)),
    },
    sessionStorage: {
      getItem: (key) => (storage.has(key) ? storage.get(key) : null),
      setItem: (key, value) => storage.set(key, String(value)),
      removeItem: (key) => storage.delete(key),
    },
    setTimeout: (fn, ms) => setTimeout(fn, ms),
  };

  globalThis.window = window;
  globalThis.document = document;

  return {
    view,
    document,
    window,
    replaceStateCalls,
    storage,
    fetchCalls,
    reloads,
    dump() {
      const out = collect(view, { texts: [], buttons: [], links: [], inputs: [], html: [], forms: [], errors: [], matchText: '' });
      return {
        title: document.title,
        ariaBusy: view.getAttribute('aria-busy'),
        text: out.texts.join('\n'),
        buttons: out.buttons,
        links: out.links,
        inputs: out.inputs,
        forms: out.forms,
        errors: out.errors,
        matchText: out.matchText,
        icons: out.html.length,
      };
    },
  };
}

export { StubNode };
