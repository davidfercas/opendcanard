/* OpenCanard web console: structure of the connection on the left, SQL console on the right. */
(function () {
	'use strict';

	var U = window.SqlUtil;
	var $ = function (id) { return document.getElementById(id); };

	var state = {
		token: null,
		session: null,
		catalog: null,
		columns: {},            // table key -> column list, loaded when a table is opened in the tree
		expanded: new Set(),
		selected: null,
		storages: [],
		sources: [],          // MySQL, PostgreSQL, SQLite and Delta sources (#39)
		sourceCatalog: {},    // source name -> { loading, error, schemas }
		sourceColumns: {},    // source \0 schema \0 table -> { loading, error, columns }
		sourceTypes: [],
		manageSources: false, // may add, edit and remove sources (LOAD_EXTENSIONS and not READ_ONLY)
		storageWarning: null,
		bucket: {},               // storage name -> folder path -> { folders, files, nextToken, loading, error }
		s3open: new Set(),
		epoch: 0,                 // bumped on every sign in and sign out; replies from an older epoch are dropped
		users: [],                // users listed in Administration > Users (admins only)
		roles: [],                // roles listed in Administration > Roles (admins only)
		privileges: [],           // grantable privileges [{name, description}] (admins only)
		history: [],              // past queries of the signed-in user, newest first
		historySize: 10
	};

	// ---------- small helpers ----------

	function store(key, value) {
		try {
			if (value === undefined) return window.localStorage.getItem(key);
			if (value === null) window.localStorage.removeItem(key); else window.localStorage.setItem(key, value);
		} catch (e) { /* storage can be blocked */ }
		return null;
	}

	function tokenStore(value) {
		try {
			if (value === undefined) return window.sessionStorage.getItem('oc.token');
			if (value === null) window.sessionStorage.removeItem('oc.token'); else window.sessionStorage.setItem('oc.token', value);
		} catch (e) { /* storage can be blocked */ }
		return null;
	}

	function el(tag, attrs, children) {
		var node = document.createElement(tag);
		Object.keys(attrs || {}).forEach(function (k) {
			if (k === 'class') node.className = attrs[k];
			else if (k === 'text') node.textContent = attrs[k];
			else node.setAttribute(k, attrs[k]);
		});
		(children || []).forEach(function (c) { if (c) node.appendChild(c); });
		return node;
	}

	function icon(id, cls) {
		var svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
		svg.setAttribute('class', 'ico ' + (cls || ''));
		var use = document.createElementNS('http://www.w3.org/2000/svg', 'use');
		use.setAttribute('href', '#' + id);
		svg.appendChild(use);
		return svg;
	}

	function plural(n, word) { return n.toLocaleString('en-US') + ' ' + word + (n === 1 ? '' : 's'); }

	// ---------- server calls ----------

	function api(path, options) {
		options = options || {};
		var headers = { 'Accept': 'application/json' };
		if (state.token) headers['Authorization'] = 'Bearer ' + state.token;
		if (options.body !== undefined) headers['Content-Type'] = 'application/json';
		return fetch(path, {
			method: options.method || 'GET',
			headers: headers,
			body: options.body !== undefined ? JSON.stringify(options.body) : undefined
		}).then(function (res) {
			return res.text().then(function (text) {
				var data = null;
				try { data = text ? JSON.parse(text) : null; } catch (e) { data = null; }
				if (res.status === 401 && state.token) {
					showLogin('Your session ended. Sign in again.');
					throw new Error('Your session ended. Sign in again.');
				}
				if (!res.ok) {
					var message = (data && (data.error || data.title)) || text || res.statusText;
					var error = new Error(message);
					error.status = res.status;
					error.data = data;
					throw error;
				}
				return data;
			});
		}, function () {
			throw new Error('Cannot reach the server. Check that OpenCanard is running.');
		});
	}

	// ---------- sign in ----------

	/**
	 * Puts every panel back to its empty state, so nothing from a previous session (an error in the tree, a
	 * failed query, a result of another user) is still on screen after signing in or out.
	 */
	function resetPanels() {
		state.epoch++;
		state.session = null;
		state.catalog = null;
		state.columns = {};
		state.expanded = new Set();
		state.selected = null;
		state.history = [];
		state.storages = [];
		state.sources = [];
		state.sourceTypes = [];
		state.sourceCatalog = {};
		state.sourceColumns = {};
		state.manageSources = false;
		state.storageWarning = null;
		$('addStorageBtn').hidden = true;
		state.bucket = {};
		state.s3open = new Set();
		firstLoad = true;
		['storageDialog', 'removeDialog', 'deleteUserDialog', 'userRolesDialog', 'deleteRoleDialog', 'privilegesDialog', 'sourceDialog', 'prefsDialog', 'resetPasswordDialog', 'tpchDialog'].forEach(function (id) {
			var d = $(id);
			if (d && d.open) d.close();
		});
		$('storageList').textContent = '';
		$('refreshBtn').classList.remove('busy');
		$('filter').value = '';
		$('tree').textContent = '';
		closeHistory();
		$('historyList').textContent = '';
		closeMenus();
		closeAllTabs();   // also empties Shell 1's result and removes the other Shell tabs
		$('adminMenu').hidden = true;
		$('usersList').textContent = '';
		$('rolesList').textContent = '';
		state.users = [];
		state.roles = [];
		tpch.status = null;
		tpch.running = false;
		tpch.queryId = null;
		renderTpchItem();
	}

	function showLogin(message) {
		state.token = null;
		tokenStore(null);
		resetPanels();
		$('app').hidden = true;
		$('login').hidden = false;
		var err = $('loginError');
		err.hidden = !message;
		err.textContent = message || '';
		$('pass').value = '';
		$('user').focus();
	}

	$('loginForm').addEventListener('submit', function (event) {
		event.preventDefault();
		var err = $('loginError');
		err.hidden = true;
		var body = { username: $('user').value.trim(), password: $('pass').value };
		fetch('/api/login', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) })
			.then(function (res) {
				if (res.status === 401) throw new Error('Wrong user name or password.');
				if (res.status === 429) {
					// locked after too many failed sign-ins (#26); the server says for how long
					return res.text().then(function (text) {
						var message = text;
						try { message = JSON.parse(text).title || text; } catch (ignored) { /* plain text */ }
						throw new Error(message || 'Too many failed sign-ins. Try again later.');
					});
				}
				if (!res.ok) throw new Error('Sign in failed (' + res.status + ').');
				return res.json();
			})
			.then(function (data) {
				state.token = data.token;
				tokenStore(data.token);
				return startApp();
			})
			.catch(function (e) {
				err.textContent = e instanceof TypeError ? 'Cannot reach the server. Check that OpenCanard is running.' : e.message;
				err.hidden = false;
			});
	});

	$('logoutBtn').addEventListener('click', function () { showLogin(); });

	function startApp() {
		return api('/api/session').then(function (session) {
			resetPanels();
			state.session = session;
			state.historySize = typeof session.historySize === 'number' ? Math.max(0, session.historySize) : 10;
			state.history = loadHistory();
			$('history').hidden = state.historySize === 0;
			$('loginError').hidden = true;
			$('loginError').textContent = '';
			$('login').hidden = true;
			$('app').hidden = false;
			$('who').textContent = session.username + (session.admin ? ' (admin)' : '');
			$('adminMenu').hidden = !session.admin; // the server checks the role again on every call
			$('connLabel').textContent = session.admin ? 'Metadata database' : session.readOnly ? 'Personal database (read-only)' : 'Personal database';
			state.manageSources = !!session.manageSources; // the server checks it again on every change
			$('addStorageBtn').hidden = !state.manageSources;
			$('sql').focus();
			loadStorages();
			refreshTpch();
			return loadCatalog(true);
		});
	}

	// ---------- structure tree ----------

	var firstLoad = true;

	function loadCatalog(initial) {
		var btn = $('refreshBtn');
		var epoch = state.epoch;
		btn.classList.add('busy');
		return api('/api/catalog').then(function (catalog) {
			if (epoch !== state.epoch) return;
			state.catalog = catalog;
			if (initial || firstLoad) expandDefaults(catalog);
			firstLoad = false;
			renderTree();
		}).catch(function (e) {
			if (epoch !== state.epoch) return;
			state.catalog = null;
			var tree = $('tree');
			tree.textContent = '';
			tree.appendChild(el('div', { class: 'tree-empty', text: e.message }));
		}).then(function () { if (epoch === state.epoch) btn.classList.remove('busy'); });
	}

	function expandDefaults(catalog) {
		catalog.databases.forEach(function (db) {
			state.expanded.add(key('db', db.name));
			db.schemas.forEach(function (schema) {
				if (schema.system) return;
				state.expanded.add(key('schema', db.name, schema.name));
				state.expanded.add(key('tables', db.name, schema.name));
				state.expanded.add(key('views', db.name, schema.name));
			});
		});
	}

	function key() { return JSON.stringify(Array.prototype.slice.call(arguments)); }

	function renderTree() {
		var tree = $('tree');
		var filter = $('filter').value.trim().toLowerCase();
		var filtering = filter.length > 0;
		var scroll = tree.scrollTop;
		tree.textContent = '';

		if (!state.catalog || state.catalog.databases.length === 0) {
			tree.appendChild(el('div', { class: 'tree-empty', text: 'This connection has no databases.' }));
			return;
		}

		var multiDb = state.catalog.databases.length > 1;
		var root = el('ul', { role: 'group' });
		var shown = 0;

		function matches(name) { return !filtering || name.toLowerCase().indexOf(filter) >= 0; }
		function isOpen(k) { return filtering || state.expanded.has(k); }

		state.catalog.databases.forEach(function (db) {
			var dbItems = [];
			db.schemas.forEach(function (schema) {
				var tables = schema.tables.filter(function (t) { return t.type === 'TABLE' && matches(t.name); });
				var views = schema.tables.filter(function (t) { return t.type === 'VIEW' && matches(t.name); });
				var indexes = schema.indexes.filter(function (i) { return matches(i.name); });
				if (filtering && tables.length + views.length + indexes.length === 0) return;

				var schemaKey = key('schema', db.name, schema.name);
				var groups = [];
				if (tables.length) groups.push(group('Tables', 'tables', tables.length, tables.map(function (t) { return tableItem(db.name, schema.name, t, 'i-table', multiDb); })));
				if (views.length) groups.push(group('Views', 'views', views.length, views.map(function (t) { return tableItem(db.name, schema.name, t, 'i-view', multiDb); })));
				if (indexes.length) groups.push(group('Indexes', 'indexes', indexes.length, indexes.map(function (i) { return indexItem(i); })));
				shown += tables.length + views.length + indexes.length;

				function group(label, kind, count, items) {
					var gk = key(kind, db.name, schema.name);
					return branch(node({ depth: 2, key: gk, expandable: true, open: isOpen(gk), icon: null, name: label, sub: String(count), cls: 'group' }), items, isOpen(gk));
				}

				dbItems.push(branch(node({ depth: 1, key: schemaKey, expandable: true, open: isOpen(schemaKey), icon: 'i-schema',
					name: schema.name, cls: schema.system ? 'is-system' : '' }), groups, isOpen(schemaKey)));
			});
			if (filtering && dbItems.length === 0) return;
			var dbKey = key('db', db.name);
			root.appendChild(branch(node({ depth: 0, key: dbKey, expandable: true, open: isOpen(dbKey), icon: 'i-db', name: db.name }), dbItems, isOpen(dbKey)));
		});

		if (filtering && shown === 0) {
			tree.appendChild(el('div', { class: 'tree-empty', text: 'Nothing matches "' + $('filter').value.trim() + '".' }));
			return;
		}
		tree.appendChild(root);
		tree.scrollTop = scroll;
	}

	/** li with the row of the node and, when open, its children */
	function branch(row, children, open) {
		var li = el('li', { role: 'none' }, [row]);
		if (open && children.length) {
			var ul = el('ul', { role: 'group' });
			children.forEach(function (c) { ul.appendChild(c); });
			li.appendChild(ul);
		}
		return li;
	}

	function node(o) {
		var btn = el('button', { type: 'button', class: 'node ' + (o.cls || ''), role: 'treeitem', 'data-key': o.key });
		btn.style.setProperty('--depth', o.depth);
		if (o.expandable) btn.setAttribute('aria-expanded', String(!!o.open));
		btn.setAttribute('aria-selected', String(state.selected === o.key));
		var chev = icon('i-chevron', 'chev' + (o.expandable ? '' : ' none'));
		btn.appendChild(chev);
		if (o.icon) { var k = icon(o.icon, 'kind'); btn.appendChild(k); }
		btn.appendChild(el('span', { class: 'name', text: o.name }));
		if (o.sub) btn.appendChild(el('span', { class: 'sub', text: o.sub }));
		if (o.title) btn.title = o.title;
		btn.addEventListener('click', function () { onNodeClick(o); });
		if (o.onOpen) btn.addEventListener('dblclick', o.onOpen);
		if (!o.onOpen) return btn;
		var actions = [btn];
		if (o.onDetails) actions.push(detailsButton(o.name, o.onDetails));
		var open = el('button', { type: 'button', class: 'open-btn', title: 'Select rows from ' + o.name, 'aria-label': 'Select rows from ' + o.name }, [icon('i-play')]);
		open.addEventListener('click', o.onOpen);
		actions.push(open);
		return el('div', { class: 'row' }, actions);
	}

	/** Magnifier of a table or view: opens its details in a tab (#43). */
	function detailsButton(name, onClick) {
		var b = el('button', { type: 'button', class: 'open-btn details-btn', title: 'Details of ' + name, 'aria-label': 'Details of ' + name }, [icon('i-search')]);
		b.addEventListener('click', function (event) { event.stopPropagation(); onClick(); });
		return b;
	}

	function tableItem(db, schema, table, iconId, multiDb) {
		var tk = key('table', db, schema, table.name);
		var open = state.expanded.has(tk);
		var cols = state.columns[tk];
		var children = [];
		if (open && cols) {
			children = cols.map(function (c) {
				var b = el('button', { type: 'button', class: 'node column', role: 'treeitem', title: c.name + ' ' + c.type + (c.nullable ? '' : ' NOT NULL') + (c.default ? ' DEFAULT ' + c.default : '') });
				b.style.setProperty('--depth', 3);
				b.appendChild(icon('i-chevron', 'chev none'));
				b.appendChild(icon(c.primaryKey ? 'i-key' : 'i-column', c.primaryKey ? 'pk' : 'kind'));
				b.appendChild(el('span', { class: 'name', text: c.name }));
				b.appendChild(el('span', { class: 'sub', text: c.type }));
				return el('li', { role: 'none' }, [b]);
			});
		} else if (open) {
			children = [el('li', { role: 'none' }, [el('div', { class: 'tree-empty', text: 'Loading columns' })])];
		}
		var row = node({ depth: 3, key: tk, expandable: true, open: open, icon: iconId, name: table.name,
			cls: 'leaf-type', table: { db: db, schema: schema, name: table.name },
			onOpen: function (event) { event.stopPropagation(); openTable(db, schema, table.name, multiDb); },
			onDetails: function () { openTableDetails(db, schema, table.name, iconId, multiDb); } });
		var li = el('li', { role: 'none' }, [row]);
		if (children.length) {
			var ul = el('ul', { role: 'group' });
			children.forEach(function (c) { ul.appendChild(c); });
			li.appendChild(ul);
		}
		return li;
	}

	function indexItem(index) {
		var b = node({ depth: 3, key: key('index', index.name), expandable: false, icon: 'i-index', name: index.name, sub: index.table,
			title: (index.unique ? 'Unique index on ' : 'Index on ') + index.table });
		return el('li', { role: 'none' }, [b]);
	}

	function onNodeClick(o) {
		state.selected = o.key;
		if (o.expandable) {
			var wasOpen = state.expanded.has(o.key);
			if (wasOpen) state.expanded.delete(o.key); else state.expanded.add(o.key);
			if (!wasOpen && o.table && !state.columns[o.key]) {
				loadColumns(o);
			}
		}
		renderTree();
		var again = $('tree').querySelector('[data-key="' + cssEscape(o.key) + '"]');
		if (again) again.focus();
	}

	function cssEscape(text) { return text.replace(/\\/g, '\\\\').replace(/"/g, '\\"'); }

	function loadColumns(o) {
		var t = o.table;
		var url = '/api/columns?catalog=' + encodeURIComponent(t.db) + '&schema=' + encodeURIComponent(t.schema) + '&table=' + encodeURIComponent(t.name);
		var epoch = state.epoch;
		api(url).then(function (cols) {
			if (epoch === state.epoch) state.columns[o.key] = cols;
		}, function (e) {
			if (epoch !== state.epoch) return;
			state.columns[o.key] = [];
			showError(e.message);
		}).then(function () { if (epoch === state.epoch) renderTree(); });
	}

	$('filter').addEventListener('input', renderTree);
	$('refreshBtn').addEventListener('click', function () { state.columns = {}; loadCatalog(false); });

	function openTable(db, schema, table, multiDb) {
		showQueryTab();
		$('sql').value = U.selectAll(schema, table, 100, multiDb ? db : null);
		onEditorChange();
		run();
	}


	// ---------- S3 storages ----------

	function loadStorages() {
		var epoch = state.epoch;
		loadSources();
		return api('/api/storages').then(function (list) {
			if (epoch !== state.epoch) return;
			state.storages = list;
			renderStorages();
		}, function (e) {
			if (epoch !== state.epoch) return;
			state.storages = [];
			var box = $('storageList');
			box.textContent = '';
			box.appendChild(el('div', { class: 'storage-empty', text: e.message }));
		});
	}

	function renderStorages() {
		var box = $('storageList');
		var scroll = box.scrollTop;
		box.textContent = '';
		if (state.storageWarning) {
			box.appendChild(el('p', { class: 'storage-warning', role: 'status', text: state.storageWarning }));
		}
		if (state.storages.length === 0 && state.sources.length === 0) {
			var empty = el('div', { class: 'storage-empty' }, [
				el('p', { text: state.manageSources
					? 'No source yet. Add an S3 bucket, a MySQL, PostgreSQL or SQLite database, or a Delta table.'
					: 'No source yet. Adding sources needs the privilege LOAD_EXTENSIONS: ask an admin.' })
			]);
			box.appendChild(empty);
			return;
		}
		state.storages.forEach(function (s) {
			var storageKey = key('s3', s.name, '');
			var open = state.s3open.has(storageKey);
			var reload = el('button', { type: 'button', class: 'icon-btn', title: 'Reload the contents of ' + s.name, 'aria-label': 'Reload the contents of ' + s.name }, [icon('i-refresh')]);
			var edit = el('button', { type: 'button', class: 'icon-btn', title: 'Edit ' + s.name, 'aria-label': 'Edit ' + s.name }, [icon('i-edit')]);
			reload.addEventListener('click', function () {
				// forget what was listed for this bucket only; it opens and its open folders are listed again
				delete state.bucket[s.name];
				state.s3open.add(storageKey);
				renderStorages();
			});
			var remove = el('button', { type: 'button', class: 'icon-btn', title: 'Remove ' + s.name, 'aria-label': 'Remove ' + s.name }, [icon('i-trash')]);
			edit.addEventListener('click', function () { openStorageForm(s); });
			remove.addEventListener('click', function () { openRemove(s); });
			var where = s.url + (s.endpoint ? ' at ' + s.endpoint : '');
			var main = el('button', { type: 'button', class: 'storage-main', 'aria-expanded': String(open), title: where }, [
				icon('i-chevron', 'chev'),
				icon('i-bucket', 'kind'),
				el('span', { class: 'text' }, [el('span', { class: 's-name', text: s.name }), el('span', { class: 's-url' + (s.secretReadable === false ? ' bad' : ''), text: s.secretReadable === false ? 'Secret must be entered again' : s.url })])
			]);
			main.addEventListener('click', function () {
				if (state.s3open.has(storageKey)) state.s3open.delete(storageKey); else state.s3open.add(storageKey);
				renderStorages();
			});
			box.appendChild(el('div', { class: 'storage' }, [main, el('div', { class: 'actions' }, state.manageSources ? [reload, edit, remove] : [reload])]));
			if (open) {
				var rows = [];
				bucketRows(s, '', 1, rows);
				rows.forEach(function (r) { box.appendChild(r); });
			}
		});
		if (state.storages.length) {
			box.appendChild(el('p', { class: 'storage-hint', text: 'Read files in SQL with s3://bucket/path, for example read_csv(\'s3://' + state.storages[0].bucket + '/file.csv\').' }));
		}
		renderSourceItems(box);
		box.scrollTop = scroll;
	}

	// ---------- external sources: MySQL, PostgreSQL, SQLite, Delta (#39) ----------

	function loadSources() {
		var epoch = state.epoch;
		return api('/api/sources').then(function (data) {
			if (epoch !== state.epoch) return;
			state.sources = (data && data.sources) || [];
			state.sourceTypes = (data && data.types) || [];
			state.sourceCatalog = {};   // a source may have changed: its structure is read again when opened
			state.sourceColumns = {};
			renderStorages();
		}, function () {
			if (epoch !== state.epoch) return;
			state.sources = [];
		});
	}

	function sourceWhere(s) {
		if (s.type === 'MYSQL' || s.type === 'POSTGRES') {
			return (s.username ? s.username + '@' : '') + s.host + ':' + s.port + (s.database ? '/' + s.database : '');
		}
		return s.path || '';
	}

	function renderSourceItems(box) {
		if (!state.sources.length) return;
		state.sources.forEach(function (s) {
			var bad = s.status === 'error';
			var srcKey = key('src', s.name, '');
			var open = state.s3open.has(srcKey) && !bad;
			var line = bad ? s.error : s.typeLabel + (s.readOnly ? ' · read-only' : '') + ' · ' + sourceWhere(s);
			var main = el('button', { type: 'button', class: 'storage-main', 'aria-expanded': String(open), title: s.typeLabel + ': ' + sourceWhere(s) + (bad ? '\n' + s.error : '') }, [
				icon('i-chevron', 'chev' + (bad ? ' none' : '')),
				icon('i-db', 'kind'),
				el('span', { class: 'text' }, [
					el('span', { class: 's-name', text: s.name }),
					el('span', { class: 's-url' + (bad ? ' bad' : ''), text: line })
				])
			]);
			main.addEventListener('click', function () {
				if (bad) return;
				if (state.s3open.has(srcKey)) state.s3open.delete(srcKey); else state.s3open.add(srcKey);
				renderStorages();
			});
			var reload = el('button', { type: 'button', class: 'icon-btn', title: 'Reload the structure of ' + s.name, 'aria-label': 'Reload the structure of ' + s.name }, [icon('i-refresh')]);
			reload.addEventListener('click', function () {
				forgetSourceStructure(s.name);
				state.s3open.add(srcKey);
				renderStorages();
			});
			var actions = bad ? [] : [reload];
			if (state.manageSources) {
				var edit = el('button', { type: 'button', class: 'icon-btn', title: 'Edit ' + s.name, 'aria-label': 'Edit ' + s.name }, [icon('i-edit')]);
				var remove = el('button', { type: 'button', class: 'icon-btn', title: 'Remove ' + s.name, 'aria-label': 'Remove ' + s.name }, [icon('i-trash')]);
				edit.addEventListener('click', function () { openSourceForm(s); });
				remove.addEventListener('click', function () { openRemoveSource(s); });
				actions = actions.concat([edit, remove]);
			}
			box.appendChild(el('div', { class: 'storage' }, [main, el('div', { class: 'actions' }, actions)]));
			if (open) {
				var rows = [];
				sourceRows(s, rows);
				rows.forEach(function (r) { box.appendChild(r); });
			}
		});
		box.appendChild(el('p', { class: 'storage-hint', text: 'Query a source by its name, for example SELECT * FROM ' + state.sources[0].name + (state.sources[0].type === 'POSTGRES' ? '.public.' : '.') + 'my_table.' }));
	}

	// ---------- structure of a source: schemas > tables and views > columns, read on demand ----------

	function forgetSourceStructure(name) {
		delete state.sourceCatalog[name];
		Object.keys(state.sourceColumns).forEach(function (k) {
			if (k.indexOf(name + '\u0000') === 0) delete state.sourceColumns[k];
		});
	}

	function loadSourceCatalog(s) {
		var entry = state.sourceCatalog[s.name] = { loading: true, error: null, schemas: [] };
		var epoch = state.epoch;
		api('/api/sources/' + encodeURIComponent(s.name) + '/catalog').then(function (data) {
			if (epoch !== state.epoch || state.sourceCatalog[s.name] !== entry) return;
			var db = data && data.databases && data.databases[0];
			entry.schemas = db ? db.schemas.filter(function (sc) { return !sc.system; }) : [];
		}, function (e) {
			if (epoch !== state.epoch || state.sourceCatalog[s.name] !== entry) return;
			entry.error = e.message;
		}).then(function () {
			entry.loading = false;
			if (epoch === state.epoch) renderStorages();
		});
	}

	function loadSourceColumns(s, schema, table, colKey) {
		var entry = state.sourceColumns[colKey] = { loading: true, error: null, columns: [] };
		var epoch = state.epoch;
		var q = '?catalog=' + encodeURIComponent(s.name) + '&schema=' + encodeURIComponent(schema) + '&table=' + encodeURIComponent(table);
		api('/api/columns' + q).then(function (cols) {
			if (epoch !== state.epoch || state.sourceColumns[colKey] !== entry) return;
			entry.columns = cols || [];
		}, function (e) {
			if (epoch !== state.epoch || state.sourceColumns[colKey] !== entry) return;
			entry.error = e.message;
		}).then(function () {
			entry.loading = false;
			if (epoch === state.epoch) renderStorages();
		});
	}

	function sourceRows(s, into) {
		var cat = state.sourceCatalog[s.name];
		if (!cat) {
			loadSourceCatalog(s);
			cat = state.sourceCatalog[s.name];
		}
		if (cat.loading) { into.push(bucketNote(1, 'Loading…')); return; }
		if (cat.error) {
			var note = bucketNote(1, cat.error);
			note.classList.add('bad');
			into.push(note);
			return;
		}
		if (!cat.schemas.length) { into.push(bucketNote(1, 'No tables')); return; }
		// a single schema (SQLite, Delta, most MySQL databases) is not shown as a level of its own
		var flat = cat.schemas.length === 1;
		cat.schemas.forEach(function (sc) {
			var depth = 1;
			if (!flat) {
				var scKey = key('src', s.name, sc.name);
				var scOpen = state.s3open.has(scKey);
				var scBtn = bucketNode(1, 'i-schema', sc.name, String(sc.tables.length), scOpen);
				scBtn.addEventListener('click', function () {
					if (state.s3open.has(scKey)) state.s3open.delete(scKey); else state.s3open.add(scKey);
					renderStorages();
				});
				into.push(scBtn);
				if (!scOpen) return;
				depth = 2;
			}
			if (!sc.tables.length) { into.push(bucketNote(depth, 'Empty')); return; }
			sc.tables.forEach(function (t) {
				var tKey = key('src', s.name, sc.name + '\u0000' + t.name);
				var tOpen = state.s3open.has(tKey);
				var tBtn = bucketNode(depth, t.type === 'VIEW' ? 'i-view' : 'i-table', t.name, '', tOpen);
				tBtn.title = s.name + '.' + sc.name + '.' + t.name + (t.type === 'VIEW' ? ' (view)' : '');
				tBtn.addEventListener('click', function () {
					if (state.s3open.has(tKey)) state.s3open.delete(tKey); else state.s3open.add(tKey);
					renderStorages();
				});
				var run = function () { openTable(s.name, sc.name, t.name, true); };
				tBtn.addEventListener('dblclick', run);
				var play = el('button', { type: 'button', class: 'open-btn', title: 'Select rows from ' + t.name, 'aria-label': 'Select rows from ' + t.name }, [icon('i-play')]);
				play.addEventListener('click', run);
				var details = detailsButton(t.name, function () { openTableDetails(s.name, sc.name, t.name, t.type === 'VIEW' ? 'i-view' : 'i-table', true); });
				into.push(el('div', { class: 'row' }, [tBtn, details, play]));
				if (tOpen) columnRows(s, sc.name, t.name, depth + 1, into);
			});
		});
	}

	function columnRows(s, schema, table, depth, into) {
		var colKey = s.name + '\u0000' + schema + '\u0000' + table;
		var entry = state.sourceColumns[colKey];
		if (!entry) {
			loadSourceColumns(s, schema, table, colKey);
			entry = state.sourceColumns[colKey];
		}
		if (entry.loading) { into.push(bucketNote(depth, 'Loading…')); return; }
		if (entry.error) {
			var note = bucketNote(depth, entry.error);
			note.classList.add('bad');
			into.push(note);
			return;
		}
		entry.columns.forEach(function (c) {
			var node = bucketNode(depth, c.primaryKey ? 'i-key' : 'i-column', c.name, c.type, null);
			node.title = c.name + ' ' + c.type + (c.nullable === false ? ' NOT NULL' : '') + (c.primaryKey ? ' (primary key)' : '');
			into.push(node);
		});
	}

	var sourceDialog = $('sourceDialog');
	var editingSource = null;

	var PATH_HELP = {
		SQLITE: 'Full path of the SQLite file on the server, inside the folders an admin allows.',
		DELTA: 'Location of the Delta table, inside one of your S3 storages, for example s3://bucket/folder/table.'
	};

	function sourceType() { return $('srcType').value; }

	function showSourceFields() {
		var type = sourceType();
		var net = type === 'MYSQL' || type === 'POSTGRES';
		sourceDialog.querySelectorAll('[data-for]').forEach(function (f) {
			var role = f.getAttribute('data-for');
			f.hidden = role === 'net' ? !net : role === 'path' ? (type !== 'SQLITE' && type !== 'DELTA') : (type === 'DELTA' || type === 'S3');
		});
		$('srcName').closest('.field').hidden = type === 'S3';
		$('srcPathHelp').textContent = PATH_HELP[type] || '';
		$('srcPath').placeholder = type === 'DELTA' ? 's3://bucket/folder/table' : '/data/shared/file.sqlite';
		if (net && !editingSource) {
			var def = state.sourceTypes.filter(function (t) { return t.type === type; })[0];
			if (def && (!$('srcPort').value || $('srcPort').value === '3306' || $('srcPort').value === '5432')) $('srcPort').value = String(def.defaultPort);
		}
		var info = state.sourceTypes.filter(function (t) { return t.type === type; })[0];
		var note = $('srcExtNote');
		note.hidden = !(info && !info.installed);
		note.textContent = info && !info.installed ? 'The extension ' + info.extension + ' is not installed on the server. You can save the source, but it will not connect until an admin installs it (Administration › Extensions).' : '';
		$('sourceTest').hidden = type === 'S3';
		$('sourceSave').textContent = type === 'S3' ? 'Continue' : 'Save source';
	}

	function openSourceForm(source) {
		editingSource = source || null;
		$('sourceForm').reset();
		showFormError('sourceError', '');
		showSourceTest('', true);
		$('sourceTitle').textContent = editingSource ? 'Edit ' + editingSource.name : 'Add source';
		$('srcType').value = editingSource ? editingSource.type : 'S3';
		$('srcType').disabled = !!editingSource;
		$('srcName').value = editingSource ? editingSource.name : '';
		$('srcName').disabled = !!editingSource;
		$('srcHost').value = editingSource && editingSource.host || '';
		$('srcPort').value = editingSource && editingSource.port ? String(editingSource.port) : '';
		$('srcDatabase').value = editingSource && editingSource.database || '';
		$('srcUser').value = editingSource && editingSource.username || '';
		$('srcPath').value = editingSource && editingSource.path || '';
		$('srcReadOnly').checked = editingSource ? !!editingSource.readOnly : true;
		$('srcPassword').placeholder = editingSource && editingSource.hasPassword ? 'Leave empty to keep the current password' : '';
		$('srcPasswordHelp').textContent = editingSource && editingSource.hasPassword ? 'A password is stored. Type a new one only to replace it.' : 'Stored encrypted. It is never shown again.';
		// admins work on the shared metadata database: they add S3 storages only
		Array.prototype.forEach.call($('srcType').options, function (o) { o.hidden = o.value !== 'S3' && !!(state.session && state.session.admin); });
		$('sourceSave').disabled = false;
		showSourceFields();
		sourceDialog.showModal();
		(editingSource ? ($('srcHost').closest('.field').hidden ? $('srcPath') : $('srcHost')) : $('srcType')).focus();
	}

	function readSourceForm() {
		return {
			name: editingSource ? editingSource.name : $('srcName').value.trim(),
			type: sourceType(),
			host: $('srcHost').value.trim(),
			port: $('srcPort').value.trim(),
			database: $('srcDatabase').value.trim(),
			username: $('srcUser').value.trim(),
			password: $('srcPassword').value,
			path: $('srcPath').value.trim(),
			readOnly: $('srcReadOnly').checked
		};
	}

	function showSourceTest(message, ok) {
		var box = $('sourceTestResult');
		box.textContent = message || '';
		box.hidden = !message;
		box.className = 'test-result ' + (ok ? 'ok' : 'bad');
	}

	$('srcType').addEventListener('change', showSourceFields);
	$('sourceForm').addEventListener('input', function () { showSourceTest('', true); });
	$('sourceCancel').addEventListener('click', function () { sourceDialog.close(); });
	sourceDialog.addEventListener('mousedown', function (event) { if (event.target === sourceDialog) sourceDialog.close(); });

	$('sourceTest').addEventListener('click', function () {
		showFormError('sourceError', '');
		showSourceTest('Connecting…', true);
		var btn = $('sourceTest');
		btn.disabled = true;
		api('/api/sources/test', { method: 'POST', body: readSourceForm() }).then(function (r) {
			showSourceTest(r.message, r.ok);
		}, function (e) {
			showSourceTest(e.message, false);
		}).then(function () { btn.disabled = false; });
	});

	$('sourceForm').addEventListener('submit', function (event) {
		event.preventDefault();
		showFormError('sourceError', '');
		if (sourceType() === 'S3') {
			// S3 keeps its own form
			sourceDialog.close();
			openStorageForm(null);
			return;
		}
		var body = readSourceForm();
		var save = $('sourceSave');
		save.disabled = true;
		var request = editingSource
			? api('/api/sources/' + encodeURIComponent(editingSource.name), { method: 'PUT', body: body })
			: api('/api/sources', { method: 'POST', body: body });
		request.then(function (saved) {
			state.storageWarning = saved && saved.pending ? saved.pending
				: saved && saved.status === 'error' ? 'Saved "' + saved.name + '", but it did not connect: ' + saved.error
				: null;
			sourceDialog.close();
			return loadSources();
		}, function (e) {
			showFormError('sourceError', e.message);
		}).then(function () { save.disabled = false; });
	});

	function openRemoveSource(source) {
		removing = { source: true, name: source.name };
		$('removeTitle').textContent = 'Remove source';
		$('removeConfirm').textContent = 'Remove source';
		showFormError('removeError', '');
		$('removeText').textContent = 'Remove the ' + source.typeLabel + ' source "' + source.name + '"? Its saved settings and password are deleted. Nothing changes in the source itself.';
		$('removeConfirm').disabled = false;
		removeDialog.showModal();
		$('removeCancel').focus();
	}

	// ---------- bucket contents ----------

	function bucketRows(s, path, depth, into) {
		var cache = state.bucket[s.name] || (state.bucket[s.name] = {});
		var level = cache[path];
		if (!level) {
			loadBucket(s, path, null);
			level = cache[path];
		}
		level.folders.forEach(function (f) {
			var folderKey = key('s3', s.name, f.path);
			var open = state.s3open.has(folderKey);
			var btn = bucketNode(depth, 'i-schema', f.name.replace(/\/$/, ''), '', open);
			btn.addEventListener('click', function () {
				if (state.s3open.has(folderKey)) state.s3open.delete(folderKey); else state.s3open.add(folderKey);
				renderStorages();
			});
			into.push(btn);
			if (open) bucketRows(s, f.path, depth + 1, into);
		});
		level.files.forEach(function (file) {
			var btn = bucketNode(depth, 'i-file', file.name, U.formatBytes(file.size), null);
			btn.title = file.url + '\n' + file.modified;
			var sample = U.sampleQuery(file.url, 100);
			if (!sample) { into.push(btn); return; }
			var run = function () { showQueryTab(); $('sql').value = sample; onEditorChange(); runQuery(); };
			btn.addEventListener('dblclick', run);
			var play = el('button', { type: 'button', class: 'open-btn', title: 'Select rows from ' + file.name, 'aria-label': 'Select rows from ' + file.name }, [icon('i-play')]);
			play.addEventListener('click', run);
			into.push(el('div', { class: 'row' }, [btn, play]));
		});
		if (level.loading && level.folders.length + level.files.length === 0) {
			into.push(bucketNote(depth, 'Loading…'));
		} else if (level.error) {
			var retry = el('button', { type: 'button', class: 'link-btn', text: 'Try again' });
			retry.addEventListener('click', function () { loadBucket(s, path, level.nextToken); renderStorages(); });
			var note = bucketNote(depth, level.error);
			note.classList.add('bad');
			note.appendChild(document.createTextNode(' '));
			note.appendChild(retry);
			into.push(note);
		} else if (level.nextToken) {
			var more = el('button', { type: 'button', class: 'link-btn', text: level.loading ? 'Loading…' : 'Load more' });
			more.addEventListener('click', function () { loadBucket(s, path, level.nextToken); renderStorages(); });
			var moreRow = bucketNote(depth, '');
			moreRow.appendChild(more);
			into.push(moreRow);
		} else if (level.folders.length + level.files.length === 0 && !level.loading) {
			into.push(bucketNote(depth, 'Empty'));
		}
	}

	function bucketNode(depth, iconId, name, sub, open) {
		var btn = el('button', { type: 'button', class: 'node bucket-node' });
		btn.style.setProperty('--depth', depth + 1);
		if (open !== null) btn.setAttribute('aria-expanded', String(open));
		btn.appendChild(icon('i-chevron', 'chev' + (open === null ? ' none' : '')));
		btn.appendChild(icon(iconId, 'kind'));
		btn.appendChild(el('span', { class: 'name', text: name }));
		if (sub) btn.appendChild(el('span', { class: 'sub', text: sub }));
		return btn;
	}

	function bucketNote(depth, text) {
		var p = el('div', { class: 'bucket-note', text: text });
		p.style.setProperty('--depth', depth + 1);
		return p;
	}

	function loadBucket(s, path, token) {
		var cache = state.bucket[s.name] || (state.bucket[s.name] = {});
		var level = cache[path];
		if (!level || !token) {
			level = cache[path] = { folders: [], files: [], nextToken: null, loading: true, error: null };
		} else {
			level.loading = true;
			level.error = null;
		}
		var url = '/api/storages/' + encodeURIComponent(s.name) + '/objects?path=' + encodeURIComponent(path) +
			(token ? '&token=' + encodeURIComponent(token) : '');
		api(url).then(function (r) {
			level.folders = token ? level.folders.concat(r.folders) : r.folders;
			level.files = token ? level.files.concat(r.files) : r.files;
			level.nextToken = r.nextToken;
		}, function (e) {
			level.error = e.message;
		}).then(function () {
			level.loading = false;
			if (state.bucket[s.name] === cache && cache[path] === level) renderStorages();
		});
	}

	var dialog = $('storageDialog');
	var editing = null;           // the storage being edited, or null when adding

	function field(id) { return $(id); }

	function showFormError(id, message) {
		var box = $(id);
		box.textContent = message || '';
		box.hidden = !message;
	}

	function openStorageForm(storage) {
		editing = storage || null;
		var form = $('storageForm');
		form.reset();
		showFormError('storageError', '');
		showTest('', true);
		$('storageTitle').textContent = editing ? 'Edit ' + editing.name : 'Add S3 storage';
		$('stName').value = editing ? editing.name : '';
		$('stName').disabled = !!editing;
		$('stBucket').value = editing ? editing.bucket : '';
		$('stRegion').value = editing ? editing.region : '';
		$('stPrefix').value = editing ? editing.pathPrefix : '';
		$('stKey').value = editing ? editing.accessKeyId : '';
		$('stSecret').value = '';
		$('stSecret').required = false;
		var hasSecret = !!(editing && !editing.anonymous);
		$('stSecret').placeholder = hasSecret ? 'Leave empty to keep the current secret' : '';
		$('stSecretHelp').textContent = hasSecret && editing.secretReadable === false ? 'The saved secret cannot be read any more. Type it again.' : hasSecret ? 'A secret is stored. Type a new one only to replace it.' : 'Stored encrypted. It is never shown again.';
		$('stEndpoint').value = editing && editing.endpoint ? editing.endpoint : '';
		$('stStyle').value = editing && editing.endpoint ? editing.urlStyle : '';
		$('stSsl').checked = editing ? editing.useSsl : true;
		$('stAdvanced').open = !!(editing && editing.endpoint);
		$('storageSave').disabled = false;
		dialog.showModal();
		(editing ? $('stBucket') : $('stName')).focus();
	}

	function readForm() {
		var body = {
			name: $('stName').value.trim(),
			bucket: $('stBucket').value.trim(),
			region: $('stRegion').value.trim(),
			pathPrefix: $('stPrefix').value.trim(),
			accessKeyId: $('stKey').value.trim(),
			secretAccessKey: $('stSecret').value,
			endpoint: $('stEndpoint').value.trim(),
			urlStyle: $('stStyle').value,
			useSsl: $('stSsl').checked
		};
		return body;
	}

	$('addStorageBtn').addEventListener('click', function () { openSourceForm(null); });

	// Test connection: tries the values of the form without saving them
	function showTest(message, ok) {
		var box = $('storageTestResult');
		box.textContent = message || '';
		box.hidden = !message;
		box.className = 'test-result ' + (ok ? 'ok' : 'bad');
	}

	$('storageTest').addEventListener('click', function () {
		showFormError('storageError', '');
		showTest('Connecting…', true);
		var btn = $('storageTest');
		btn.disabled = true;
		var body = readForm();
		body.name = editing ? editing.name : body.name;
		api('/api/storages/test', { method: 'POST', body: body }).then(function (r) {
			showTest(r.message, r.ok);
		}, function (e) {
			showTest(e.message, false);
		}).then(function () { btn.disabled = false; });
	});
	$('storageForm').addEventListener('input', function () { showTest('', true); });
	$('storageCancel').addEventListener('click', function () { dialog.close(); });

	$('storageForm').addEventListener('submit', function (event) {
		event.preventDefault();
		showFormError('storageError', '');
		var body = readForm();
		var save = $('storageSave');
		save.disabled = true;
		var request = editing
			? api('/api/storages/' + encodeURIComponent(editing.name), { method: 'PUT', body: body })
			: api('/api/storages', { method: 'POST', body: body });
		request.then(function (saved) {
			state.storageWarning = saved && saved.warning ? saved.warning : null;
			delete state.bucket[editing ? editing.name : body.name];
			dialog.close();
			return loadStorages();
		}, function (e) {
			showFormError('storageError', e.message);
			if (/endpoint|url style/i.test(e.message)) $('stAdvanced').open = true;
		}).then(function () { save.disabled = false; });
	});

	var removeDialog = $('removeDialog');
	var removing = null;

	function openRemove(storage) {
		removing = storage;
		$('removeTitle').textContent = 'Remove storage';
		$('removeConfirm').textContent = 'Remove storage';
		showFormError('removeError', '');
		$('removeText').textContent = 'Remove "' + storage.name + '" (' + storage.url + ')? Its saved keys are deleted. The files in the bucket are not touched.';
		$('removeConfirm').disabled = false;
		removeDialog.showModal();
		$('removeCancel').focus();
	}

	$('removeCancel').addEventListener('click', function () { removeDialog.close(); });
	$('removeForm').addEventListener('submit', function (event) {
		event.preventDefault();
		var confirm = $('removeConfirm');
		confirm.disabled = true;
		var path = removing.source ? '/api/sources/' : '/api/storages/';
		api(path + encodeURIComponent(removing.name), { method: 'DELETE' }).then(function (done) {
			state.storageWarning = done && (done.warning || done.pending) ? (done.warning || done.pending) : null;
			if (!removing.source) delete state.bucket[removing.name];
			removeDialog.close();
			return loadStorages();
		}, function (e) {
			showFormError('removeError', e.message);
		}).then(function () { confirm.disabled = false; });
	});

	// A click on the dark backdrop closes a dialog
	[dialog, removeDialog].forEach(function (d) {
		d.addEventListener('mousedown', function (event) { if (event.target === d) d.close(); });
	});

	// ---------- editor ----------

	var sqlBox = $('sql');
	var hl = $('hl');

	function onEditorChange() {
		hl.firstChild.innerHTML = U.highlight(sqlBox.value) + '\n';
		hl.scrollTop = sqlBox.scrollTop;
		hl.scrollLeft = sqlBox.scrollLeft;
		if (current === mainSession) store('oc.sql', sqlBox.value); // only Shell 1 is kept after a reload
	}

	sqlBox.addEventListener('input', onEditorChange);
	sqlBox.addEventListener('scroll', function () { hl.scrollTop = sqlBox.scrollTop; hl.scrollLeft = sqlBox.scrollLeft; });
	sqlBox.addEventListener('keydown', function (event) {
		if ((event.ctrlKey || event.metaKey) && event.key === 'Enter') {
			event.preventDefault();
			run();
		}
	});
	$('runBtn').addEventListener('click', run);

	// ---------- query tabs (#41): the Shell tabs share the editor and the result area ----------

	/**
	 * One query tab: its SQL, its result and its running query. The tab shown has its SQL in the editor and its
	 * result view in #resultBody; the others keep theirs here, and a query keeps running in a tab that is not shown.
	 */
	function newSession(name, label) {
		return { name: name, label: label, sql: '', selStart: 0, selEnd: 0, top: 0, left: 0, rTop: 0, rLeft: 0,
			view: el('div', { class: 'result-view' }), status: { html: null, text: 'Nothing run yet' }, hasRows: false,
			result: null, running: false, killing: false, queryId: null, renderId: 0, closed: false };
	}

	var mainSession = newSession('query', 'Shell 1');   // the first Shell tab, always there
	var current = mainSession;     // the query tab whose SQL is in the editor: the one shown, or the last one shown

	function saveEditor(s) {
		var body = $('resultBody');
		s.sql = sqlBox.value;
		s.selStart = sqlBox.selectionStart;
		s.selEnd = sqlBox.selectionEnd;
		s.top = sqlBox.scrollTop;
		s.left = sqlBox.scrollLeft;
		s.rTop = body.scrollTop;
		s.rLeft = body.scrollLeft;
	}

	function loadEditor(s) {
		var body = $('resultBody');
		sqlBox.value = s.sql;
		hl.firstChild.innerHTML = U.highlight(s.sql) + '\n';
		sqlBox.setSelectionRange(s.selStart, s.selEnd);
		sqlBox.scrollTop = s.top;
		sqlBox.scrollLeft = s.left;
		hl.scrollTop = sqlBox.scrollTop;
		hl.scrollLeft = sqlBox.scrollLeft;
		if (body.firstChild !== s.view || body.childNodes.length !== 1) {
			body.textContent = '';
			body.appendChild(s.view);
		}
		body.scrollTop = s.rTop;
		body.scrollLeft = s.rLeft;
		renderStatus(s);
		renderRowButtons(s);
		renderRunButtons(s);
	}

	/** The query tab running a query of this browser tab, if any. */
	function sessionOfQuery(id) {
		var found = null;
		Object.keys(tabs).forEach(function (n) {
			var t = tabs[n].session;
			if (t && id && t.queryId === id) found = t;
		});
		return found;
	}

	/** Shows the Shell tab whose SQL is in the editor (the one used last). */
	function showQueryTab() { selectTab(current.name); }

	// ---------- run and show results ----------

	function runQuery() { run(); }

	/** Random id for a query, so it can be killed before its answer arrives (crypto.randomUUID needs https). */
	function newQueryId() {
		var bytes = new Uint8Array(16);
		window.crypto.getRandomValues(bytes);
		var hex = Array.prototype.map.call(bytes, function (b) { return (b < 16 ? '0' : '') + b.toString(16); }).join('');
		return hex.slice(0, 8) + '-' + hex.slice(8, 12) + '-' + hex.slice(12, 16) + '-' + hex.slice(16, 20) + '-' + hex.slice(20);
	}

	function setRunning(s, on) {
		s.running = on;
		s.killing = false;
		if (s === current) renderRunButtons(s);
	}

	function renderRunButtons(s) {
		$('runBtn').disabled = s.running;
		var kill = $('killBtn');
		kill.hidden = !s.running;
		kill.disabled = s.killing;
		kill.lastChild.textContent = s.killing ? 'Killing…' : 'Kill';
	}

	function renderRowButtons(s) {
		$('copyBtn').hidden = !s.hasRows;
		$('csvBtn').hidden = !s.hasRows;
	}

	function setRows(s, on) {
		s.hasRows = on;
		if (s === current) renderRowButtons(s);
	}

	function killQuery(id) {
		return api('/api/queries/' + encodeURIComponent(id) + '/cancel', { method: 'POST' });
	}

	$('killBtn').addEventListener('click', function () {
		var s = current;
		if (!s.running || !s.queryId) return;
		s.killing = true;
		renderRunButtons(s);
		setStatus(s, 'Cancelling…');
		killQuery(s.queryId).catch(function (e) {
			// 404: it finished in the meantime, its result is on its way
			if (e.status !== 404) {
				s.killing = false;
				if (s === current) renderRunButtons(s);
				setStatus(s, 'Running…', ' (could not cancel: ' + e.message + ')');
			}
		});
	});

	function run() {
		showQueryTab();
		var s = current;     // the result goes to this tab, even if another one is shown when it arrives
		if (s.running) return;
		var text = sqlBox.value;
		var selected = text.slice(sqlBox.selectionStart, sqlBox.selectionEnd);
		var sql = selected.trim() ? selected : text;
		if (!sql.trim()) {
			showError(s, 'There is no SQL to run. Type a statement in the editor.');
			return;
		}

		var queryId = newQueryId();
		s.queryId = queryId;
		setRunning(s, true);
		setStatus(s, 'Running…');
		var started = performance.now();
		var epoch = state.epoch;

		api('/api/query', { method: 'POST', body: { sql: sql, maxRows: parseInt($('maxRows').value, 10), queryId: queryId } })
			.then(function (result) {
				if (epoch !== state.epoch) return; // signed out (or in as someone else) while it ran
				result.clientMs = Math.round(performance.now() - started);
				addToHistory(sql, true, result.columns.length ? plural(result.rowCount, 'row') + (result.truncated ? '+' : '') : result.message);
				if (!s.closed) {
					s.result = result;
					showResult(s, result);
				}
				if (result.columns.length === 0 || result.statements > 1 || /\b(create|drop|alter|attach|detach|rename)\b/i.test(sql)) {
					loadCatalog(false); // the script may have changed the structure
				}
			}, function (e) {
				if (epoch !== state.epoch) return;
				var cancelled = e.data && e.data.cancelled;
				addToHistory(sql, false, cancelled ? 'Cancelled' : 'Failed');
				if (s.closed) return;
				if (cancelled) showCancelled(s, e.message, /;\s*\S/.test(sql)); // more than one statement
				else showError(s, e.message);
			})
			.then(function () {
				if (epoch !== state.epoch) return;
				s.queryId = null;
				setRunning(s, false);
			});
	}

	function setStatus(s, html, text) {
		s.status = { html: html || null, text: text || '' };
		if (s === current) renderStatus(s);
	}

	function renderStatus(s) {
		var status = $('resultStatus');
		status.textContent = '';
		if (s.status.html) status.appendChild(el('strong', { text: s.status.html }));
		if (s.status.text) status.appendChild(document.createTextNode(s.status.text));
	}

	function showError(s, message) {
		s.result = null;
		s.renderId++;
		setStatus(s, 'Failed');
		setRows(s, false);
		s.view.textContent = '';
		s.view.appendChild(el('div', { class: 'error-box', role: 'alert', text: message }));
	}

	function showCancelled(s, message, script) {
		s.result = null;
		s.renderId++;
		setStatus(s, 'Cancelled');
		setRows(s, false);
		s.view.textContent = '';
		s.view.appendChild(el('div', { class: 'cancel-box', role: 'status', text: message + (script ? ' The statements of the script that ran before it are not undone.' : '') }));
	}

	// ---------- running queries ----------

	var queriesTimer = null;
	var killing = new Set();       // ids whose Kill was clicked in the Running queries tab

	function formatDuration(ms) {
		var s = Math.floor(ms / 1000);
		if (s < 60) return (ms < 10000 ? (ms / 1000).toFixed(1) : String(s)) + ' s';
		var m = Math.floor(s / 60);
		if (m < 60) return m + ' min ' + (s % 60) + ' s';
		return Math.floor(m / 60) + ' h ' + (m % 60) + ' min';
	}

	function formatTime(iso) {
		var d = new Date(iso);
		return isNaN(d) ? '' : d.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit', second: '2-digit' });
	}

	function loadQueries() {
		var btn = $('queriesRefresh');
		var epoch = state.epoch;
		btn.classList.add('busy');
		return api('/api/queries').then(function (r) {
			if (epoch !== state.epoch) return;   // signed out meanwhile
			showFormError('queriesError', '');
			renderQueries(r);
		}, function (e) {
			showFormError('queriesError', e.message);
		}).then(function () { btn.classList.remove('busy'); });
	}

	function renderQueries(r) {
		var box = $('queriesList');
		var focused = document.activeElement && box.contains(document.activeElement) ? document.activeElement.getAttribute('data-id') : null;
		$('queriesScope').textContent = r.allUsers ? 'All users (you are an admin)' : 'Your queries';
		box.textContent = '';
		var live = new Set(r.queries.map(function (q) { return q.id; }));
		killing.forEach(function (id) { if (!live.has(id)) killing.delete(id); });

		if (r.queries.length === 0) {
			box.appendChild(el('div', { class: 'queries-empty', text: r.allUsers ? 'No query is running on the server.' : 'You have no query running.' }));
			return;
		}

		var head = el('tr', {}, []);
		var cols = (r.allUsers ? [['User', 'w-user']] : []).concat([['Source', 'w-source'], ['Started', 'w-time'],
			['Running for', 'w-time'], ['SQL', ''], ['', 'w-action']]);
		cols.forEach(function (c) {
			var th = el('th', { text: c[0] });
			if (c[1]) th.className = c[1];
			if (!c[0]) th.setAttribute('aria-label', 'Kill');
			head.appendChild(th);
		});
		var tbody = el('tbody');
		r.queries.forEach(function (q) {
			var mine = sessionOfQuery(q.id);   // a query of one of this browser tab's query tabs
			var tr = el('tr', { class: q.state === 'cancelling' ? 'is-cancelling' : '' });
			if (r.allUsers) tr.appendChild(el('td', { class: 'q-user', text: q.user }));
			var source = el('td', { class: 'q-source', text: q.source });
			if (mine) source.appendChild(el('span', { class: 'q-tag', text: mine.label, title: 'Running in the tab ' + mine.label }));
			tr.appendChild(source);
			tr.appendChild(el('td', { class: 'q-time', text: formatTime(q.startedAt) }));
			tr.appendChild(el('td', { class: 'q-time num', text: formatDuration(q.elapsedMs) }));
			var sqlText = q.sql.replace(/\s+/g, ' ').trim();
			tr.appendChild(el('td', { class: 'q-sql', title: q.sql, text: sqlText }));
			var pending = q.state === 'cancelling' || killing.has(q.id);
			var kill = el('button', { type: 'button', class: 'btn kill small', 'data-id': q.id,
				'aria-label': 'Kill the query of ' + q.user + ' started at ' + formatTime(q.startedAt) }, [icon('i-stop'), document.createTextNode(pending ? 'Killing…' : 'Kill')]);
			kill.disabled = pending;
			kill.addEventListener('click', function () {
				killing.add(q.id);
				kill.disabled = true;
				kill.lastChild.textContent = 'Killing…';
				if (mine) setStatus(mine, 'Cancelling…');
				killQuery(q.id).then(loadQueries, function (e) {
					killing.delete(q.id);
					if (e.status === 404) { loadQueries(); return; } // it finished meanwhile
					showFormError('queriesError', e.message);
					kill.disabled = false;
					kill.lastChild.textContent = 'Kill';
				});
			});
			tr.appendChild(el('td', { class: 'q-action' }, [kill]));
			tbody.appendChild(tr);
		});
		box.appendChild(el('table', { class: 'grid queries' }, [el('thead', {}, [head]), tbody]));
		if (focused) {
			var again = box.querySelector('[data-id="' + cssEscape(focused) + '"]');
			if (again) again.focus();
		}
	}

	function stopQueriesTimer() {
		if (queriesTimer) clearInterval(queriesTimer);
		queriesTimer = null;
	}

	/**
	 * Refreshes the Running queries tab every 2 seconds while it is in front, and right away when it comes back to the
	 * front. Called by selectTab: showing another tab, closing this one or signing out stops the timer.
	 */
	function syncQueriesTimer() {
		if (activeTab === 'queries' && isTabOpen('queries')) {
			if (queriesTimer) return;
			loadQueries();
			queriesTimer = setInterval(function () { if (!document.hidden) loadQueries(); }, 2000);
		} else {
			stopQueriesTimer();
		}
	}

	/** Options › Running queries: a tab with the list of unfinished queries (#42). */
	$('optQueries').addEventListener('click', function () {
		closeMenus();
		if (!isTabOpen('queries')) {
			$('queriesScope').textContent = '';
			$('queriesList').textContent = '';
			$('queriesList').appendChild(el('div', { class: 'queries-empty', text: 'Loading…' }));
			showFormError('queriesError', '');
		}
		openTab('queries');
	});
	$('queriesRefresh').addEventListener('click', loadQueries);

	function showResult(s, r) {
		var body = s.view;
		body.textContent = '';
		var renderId = ++s.renderId;
		var many = r.statements > 1 ? ', result of the last of ' + r.statements + ' statements' : '';
		var time = ' in ' + r.elapsedMs + ' ms';

		if (r.columns.length === 0) {
			setStatus(s, r.message, time + many);
			setRows(s, false);
			body.appendChild(el('div', { class: 'ok-box', text: r.message + '.' }));
			return;
		}

		setStatus(s, plural(r.rowCount, 'row') + (r.truncated ? ' shown, more exist' : ''), time + many);
		setRows(s, true);

		if (r.rowCount === 0) {
			body.appendChild(el('div', { class: 'empty', text: 'The query ran and returned no rows.' }));
			return;
		}

		var numeric = r.columns.map(function (c) { return U.isNumeric(c.type); });
		var head = el('tr', {}, [el('th', { class: 'rownum', text: '#' })]);
		r.columns.forEach(function (c, i) {
			head.appendChild(el('th', { class: numeric[i] ? 'num' : '' }, [document.createTextNode(c.name), el('span', { class: 'type', text: c.type })]));
		});
		var tbody = el('tbody');
		body.appendChild(el('table', { class: 'grid' }, [el('thead', {}, [head]), tbody]));

		var next = 0;
		var CHUNK = 400;
		(function addRows() {
			if (renderId !== s.renderId) return; // a newer result replaced this one, or the tab was closed
			var frag = document.createDocumentFragment();
			var end = Math.min(next + CHUNK, r.rows.length);
			for (; next < end; next++) {
				var tr = el('tr', {}, [el('td', { class: 'rownum', text: String(next + 1) })]);
				r.rows[next].forEach(function (value, i) {
					var cell = U.cellText(value);
					var td = el('td', { text: cell.text });
					if (cell.isNull) td.className = 'null';
					else if (numeric[i]) td.className = 'num';
					if (cell.text.length > 40) td.title = cell.text.length > 600 ? cell.text.slice(0, 600) + '…' : cell.text;
					tr.appendChild(td);
				});
				frag.appendChild(tr);
			}
			tbody.appendChild(frag);
			if (next < r.rows.length) setTimeout(addRows, 0);
		})();
	}

	function csvOfResult() { return U.toCsv(current.result.columns, current.result.rows); }

	$('copyBtn').addEventListener('click', function () {
		if (!current.result) return;
		var csv = csvOfResult();
		var done = function () { var b = $('copyBtn'); b.textContent = 'Copied'; setTimeout(function () { b.textContent = 'Copy as CSV'; }, 1500); };
		if (navigator.clipboard && window.isSecureContext) {
			navigator.clipboard.writeText(csv).then(done, function () { fallbackCopy(csv); done(); });
		} else {
			fallbackCopy(csv);
			done();
		}
	});

	function fallbackCopy(text) {
		var area = el('textarea', { style: 'position:fixed;opacity:0' });
		area.value = text;
		document.body.appendChild(area);
		area.select();
		try { document.execCommand('copy'); } catch (e) { /* nothing else to try */ }
		document.body.removeChild(area);
	}

	$('csvBtn').addEventListener('click', function () {
		if (!current.result) return;
		var blob = new Blob([csvOfResult()], { type: 'text/csv;charset=utf-8' });
		var a = el('a', { href: URL.createObjectURL(blob), download: 'result.csv' });
		document.body.appendChild(a);
		a.click();
		document.body.removeChild(a);
		setTimeout(function () { URL.revokeObjectURL(a.href); }, 1000);
	});

	// ---------- query history ----------

	// Kept in this browser's localStorage, one list per user; its length comes from console.history.size.

	function historyKey() { return 'oc.history.' + (state.session ? state.session.username : ''); }

	function loadHistory() {
		var list = [];
		try { list = JSON.parse(store(historyKey()) || '[]'); } catch (e) { list = []; }
		if (!Array.isArray(list)) list = [];
		return list.filter(function (h) { return h && typeof h.sql === 'string'; }).slice(0, state.historySize);
	}

	function saveHistory() {
		store(historyKey(), state.history.length ? JSON.stringify(state.history) : null);
	}

	function addToHistory(sql, ok, summary) {
		if (!state.session || state.historySize === 0) return;
		var text = sql.trim();
		if (!text) return;
		// the same query run again moves to the top instead of taking a second place
		state.history = state.history.filter(function (h) { return h.sql !== text; });
		state.history.unshift({ sql: text, at: Date.now(), ok: ok, summary: summary || '' });
		state.history = state.history.slice(0, state.historySize);
		saveHistory();
		if (!$('historyMenu').hidden) renderHistory();
	}

	function whenText(ms) {
		var d = new Date(ms);
		var today = new Date();
		var time = d.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });
		return d.toDateString() === today.toDateString() ? time : d.toLocaleDateString() + ' ' + time;
	}

	function renderHistory() {
		var list = $('historyList');
		list.textContent = '';
		$('historyTitle').textContent = 'Recent queries (' + state.history.length + ' of ' + state.historySize + ')';
		$('historyClear').hidden = state.history.length === 0;
		if (state.history.length === 0) {
			list.appendChild(el('li', { class: 'history-empty', text: 'Queries you run appear here.' }));
			return;
		}
		state.history.forEach(function (h) {
			var preview = h.sql.replace(/\s+/g, ' ');
			var load = el('button', { type: 'button', class: 'history-load', title: h.sql.length > 2000 ? h.sql.slice(0, 2000) + '…' : h.sql }, [
				el('span', { class: 'history-sql', text: preview }),
				el('span', { class: 'history-meta' + (h.ok ? '' : ' failed'), text: whenText(h.at) + (h.summary ? ' · ' + h.summary : '') })
			]);
			load.addEventListener('click', function () { useHistory(h, false); });
			var again = el('button', { type: 'button', class: 'history-run', title: 'Run again', 'aria-label': 'Run again: ' + preview.slice(0, 80) }, [icon('i-play')]);
			again.addEventListener('click', function () { useHistory(h, true); });
			list.appendChild(el('li', { class: 'history-item' }, [load, again]));
		});
	}

	function useHistory(h, runIt) {
		closeHistory();
		sqlBox.value = h.sql;
		onEditorChange();
		sqlBox.focus();
		sqlBox.setSelectionRange(sqlBox.value.length, sqlBox.value.length);
		if (runIt) run();
	}

	function openHistory() {
		renderHistory();
		$('historyMenu').hidden = false;
		$('historyBtn').setAttribute('aria-expanded', 'true');
		var first = $('historyList').querySelector('button');
		if (first) first.focus();
	}

	function closeHistory() {
		$('historyMenu').hidden = true;
		$('historyBtn').setAttribute('aria-expanded', 'false');
	}

	$('historyBtn').addEventListener('click', function () {
		if ($('historyMenu').hidden) openHistory(); else closeHistory();
	});
	$('historyClear').addEventListener('click', function () {
		state.history = [];
		saveHistory();
		renderHistory();
		$('historyBtn').focus();
	});
	document.addEventListener('click', function (event) {
		if (!$('historyMenu').hidden && !$('history').contains(event.target)) closeHistory();
	});
	$('history').addEventListener('keydown', function (event) {
		if (event.key === 'Escape' && !$('historyMenu').hidden) {
			closeHistory();
			$('historyBtn').focus();
			event.preventDefault();
		}
		if ((event.key === 'ArrowDown' || event.key === 'ArrowUp') && !$('historyMenu').hidden) {
			var items = Array.prototype.slice.call($('historyList').querySelectorAll('.history-load'));
			var i = items.indexOf(document.activeElement);
			var next = event.key === 'ArrowDown' ? Math.min(items.length - 1, i + 1) : Math.max(0, i - 1);
			if (items[next]) { items[next].focus(); event.preventDefault(); }
		}
	});

	// ---------- administration (admin role only) ----------

	// Options (every user, #41) and Administration (admins): drop-down menus of the top bar.
	var MENUS = [{ wrap: 'optionsMenu', btn: 'optionsBtn', list: 'optionsList' }, { wrap: 'adminMenu', btn: 'adminBtn', list: 'adminList' }];

	function openMenu(m) {
		closeMenus();
		if (m.list === 'optionsList') refreshTpch();
		$(m.list).hidden = false;
		$(m.btn).setAttribute('aria-expanded', 'true');
		var first = $(m.list).querySelector('.admin-item');
		if (first) first.focus();
	}

	function closeMenus() {
		MENUS.forEach(function (m) {
			$(m.list).hidden = true;
			$(m.btn).setAttribute('aria-expanded', 'false');
		});
	}

	MENUS.forEach(function (m) {
		$(m.btn).addEventListener('click', function () {
			if ($(m.list).hidden) openMenu(m); else closeMenus();
		});
		$(m.wrap).addEventListener('keydown', function (event) {
			if (event.key === 'Escape' && !$(m.list).hidden) {
				closeMenus();
				$(m.btn).focus();
				event.preventDefault();
			}
			if ((event.key === 'ArrowDown' || event.key === 'ArrowUp') && !$(m.list).hidden) {
				var items = Array.prototype.slice.call($(m.list).querySelectorAll('.admin-item'));
				var i = items.indexOf(document.activeElement);
				var next = event.key === 'ArrowDown' ? Math.min(items.length - 1, i + 1) : Math.max(0, i - 1);
				if (items[next]) { items[next].focus(); event.preventDefault(); }
			}
		});
	});
	document.addEventListener('click', function (event) {
		MENUS.forEach(function (m) {
			if (!$(m.list).hidden && !$(m.wrap).contains(event.target)) {
				$(m.list).hidden = true;
				$(m.btn).setAttribute('aria-expanded', 'false');
			}
		});
	});

	// ---------- tabs: Shell tabs (#41) and the Administration / Options pages (#40) ----------

	var tabs = {};            // name -> { box, button, pane, session }; session only for query tabs
	var activeTab = 'query';
	var shellCount = 1;      // Shell 1 is the first tab, which is always there

	function tabBox(name) { return $('tabBar').querySelector('.tab[data-tab="' + name + '"]'); }

	function registerTab(name, box, pane, session) {
		tabs[name] = { box: box, button: box.querySelector('[role=tab]'), pane: pane, session: session || null };
	}

	registerTab('query', tabBox('query'), $('queryPane'), mainSession);
	[['users', 'usersPage'], ['roles', 'rolesPage'], ['settings', 'settingsPage'], ['extensions', 'extensionsPage'], ['loadext', 'loadExtPage'],
		['queries', 'queriesPage']]
		.forEach(function (t) { registerTab(t[0], tabBox(t[0]), $(t[1])); });

	function isTabOpen(name) { return !!tabs[name] && !tabs[name].box.hidden; }

	/** Names of the tabs on screen, in the order they are shown. */
	function openTabs() {
		return Array.prototype.slice.call($('tabBar').querySelectorAll('.tab:not([hidden])'))
			.map(function (b) { return b.getAttribute('data-tab'); });
	}

	function selectTab(name, focus) {
		var t = tabs[name];
		if (!t) return;
		if (name !== activeTab) {
			var from = tabs[activeTab];
			if (from && from.session) saveEditor(from.session);
			activeTab = name;
			var panes = [];
			Object.keys(tabs).forEach(function (n) {
				var x = tabs[n];
				var on = n === name;
				x.box.classList.toggle('is-active', on);
				x.button.setAttribute('aria-selected', String(on));
				x.button.tabIndex = on ? 0 : -1;
				if (panes.indexOf(x.pane) < 0) panes.push(x.pane);
			});
			panes.forEach(function (p) { p.hidden = p !== t.pane; });
			if (t.session) {
				// the query tabs share one pane: put this tab's SQL, result and buttons in it
				current = t.session;
				loadEditor(current);
				t.pane.setAttribute('aria-labelledby', t.button.id);
			}
			syncQueriesTimer();
		}
		if (focus) t.button.focus();
	}

	/** Opens a page as a tab (last in the strip) and shows it. True when it was open already. */
	function openTab(name) {
		var box = tabs[name].box;
		var wasOpen = !box.hidden;
		if (!wasOpen) {
			$('tabBar').appendChild(box);
			box.hidden = false;
		}
		selectTab(name);
		if (box.scrollIntoView) box.scrollIntoView({ block: 'nearest', inline: 'nearest' });
		return wasOpen;
	}

	/** Options › Shell: a new query tab with an empty editor. */
	function newShell() {
		shellCount++;
		var name = 'shell-' + shellCount;
		var label = 'Shell ' + shellCount;
		var btn = el('button', { id: 'tab-' + name, class: 'tab-btn', type: 'button', role: 'tab', 'aria-selected': 'false',
			'aria-controls': 'queryPane', tabindex: '-1' }, [icon('i-terminal'), document.createTextNode(label)]);
		var close = el('button', { class: 'tab-close', type: 'button', 'data-close': name, title: 'Close ' + label,
			'aria-label': 'Close ' + label, text: '×' });
		var box = el('div', { class: 'tab', 'data-tab': name, role: 'presentation' }, [btn, close]);
		$('tabBar').appendChild(box);
		registerTab(name, box, $('queryPane'), newSession(name, label));
		selectTab(name);
		if (box.scrollIntoView) box.scrollIntoView({ block: 'nearest', inline: 'nearest' });
		sqlBox.focus();
	}

	/** Removes a Shell tab; cancel: also cancel its running query (not on sign out, where it is just ignored). */
	function removeShell(name, cancel) {
		var t = tabs[name];
		var s = t.session;
		s.closed = true;
		s.renderId++;   // stops a result that is still being drawn
		if (cancel && s.running && s.queryId) killQuery(s.queryId).catch(function () { /* finished meanwhile */ });
		t.box.remove();
		delete tabs[name];
		if (current === s) current = mainSession;
	}

	/** Closes a tab; closing the one in front goes back to Shell 1, which cannot be closed. */
	function closeTab(name, focus) {
		if (name === 'query' || !isTabOpen(name)) return;
		if (activeTab === name) selectTab('query');
		if (tabs[name].session) removeShell(name, true);
		else if (tabs[name].details) removeDetails(name);
		else tabs[name].box.hidden = true;
		if (focus) tabs[activeTab].button.focus();
	}

	/** Clean start: only Shell 1 stays, with its SQL but no result. */
	function closeAllTabs() {
		selectTab('query');
		Object.keys(tabs).forEach(function (n) {
			if (n === 'query') return;
			if (tabs[n].session) removeShell(n, false);
			else if (tabs[n].details) removeDetails(n);
			else tabs[n].box.hidden = true;
		});
		shellCount = 1;
		var s = mainSession;
		s.result = null;
		s.renderId++;
		s.queryId = null;
		s.running = false;
		s.killing = false;
		s.hasRows = false;
		s.status = { html: null, text: 'Nothing run yet' };
		s.view.textContent = '';
		var body = $('resultBody');
		if (body.firstChild !== s.view || body.childNodes.length !== 1) {
			body.textContent = '';
			body.appendChild(s.view);
		}
		renderStatus(s);
		renderRowButtons(s);
		renderRunButtons(s);
	}

	$('tabBar').addEventListener('click', function (event) {
		var close = event.target.closest('.tab-close');
		if (close) { closeTab(close.getAttribute('data-close'), true); return; }
		var box = event.target.closest('.tab');
		if (box) selectTab(box.getAttribute('data-tab'));
	});
	// middle click closes a tab, as in a browser (mousedown: no auto-scroll cursor)
	$('tabBar').addEventListener('mousedown', function (event) {
		if (event.button === 1 && event.target.closest('.tab')) event.preventDefault();
	});
	$('tabBar').addEventListener('auxclick', function (event) {
		var box = event.button === 1 && event.target.closest('.tab');
		if (box) { event.preventDefault(); closeTab(box.getAttribute('data-tab')); }
	});
	$('tabBar').addEventListener('keydown', function (event) {
		if (!event.target.matches('[role=tab]')) return;
		var name = event.target.closest('.tab').getAttribute('data-tab');
		var list = openTabs();
		var i = list.indexOf(name);
		var next = null;
		if (event.key === 'ArrowRight') next = list[(i + 1) % list.length];
		else if (event.key === 'ArrowLeft') next = list[(i - 1 + list.length) % list.length];
		else if (event.key === 'Home') next = list[0];
		else if (event.key === 'End') next = list[list.length - 1];
		else if (event.key === 'Delete' && name !== 'query') { closeTab(name, true); event.preventDefault(); return; }
		if (next) { selectTab(next, true); event.preventDefault(); }
	});

	$('optShell').addEventListener('click', function () {
		closeMenus();
		newShell();
	});

	// ---------- table details tabs (#43) ----------

	var detailTabs = {};   // key(catalog, schema, table) in lower case -> tab name
	var detailCount = 0;

	/**
	 * Magnifier of a table or view in the left panel: a tab with its catalog and schema, type, description, who
	 * created and last changed it, and its columns. One tab per table: choosing it again brings it to the front.
	 */
	function openTableDetails(db, schema, table, iconId, multiDb) {
		var k = key(db.toLowerCase(), schema.toLowerCase(), table.toLowerCase());
		var existing = detailTabs[k];
		if (existing && tabs[existing]) {
			openTab(existing);
			loadTableDetails(existing);
			return;
		}
		detailCount++;
		var name = 'table-' + detailCount;
		var btn = el('button', { id: 'tab-' + name, class: 'tab-btn', type: 'button', role: 'tab', 'aria-selected': 'false',
			'aria-controls': 'pane-' + name, tabindex: '-1', title: db + '.' + schema + '.' + table }, [icon(iconId || 'i-table'), document.createTextNode(table)]);
		var close = el('button', { class: 'tab-close', type: 'button', 'data-close': name, title: 'Close ' + table,
			'aria-label': 'Close ' + table, text: '×' });
		var box = el('div', { class: 'tab', 'data-tab': name, role: 'presentation' }, [btn, close]);
		box.hidden = true;
		var pane = el('section', { id: 'pane-' + name, class: 'pane admin-page table-page', role: 'tabpanel', 'aria-labelledby': 'tab-' + name });
		pane.hidden = true;
		$('main').appendChild(pane);
		$('tabBar').appendChild(box);
		registerTab(name, box, pane);
		tabs[name].details = { db: db, schema: schema, table: table, key: k, multiDb: !!multiDb, info: null };
		detailTabs[k] = name;
		renderTableDetails(name, null, null);
		openTab(name);
		loadTableDetails(name);
	}

	function removeDetails(name) {
		var t = tabs[name];
		t.box.remove();
		t.pane.remove();
		if (detailTabs[t.details.key] === name) delete detailTabs[t.details.key];
		delete tabs[name];
	}

	function loadTableDetails(name) {
		var t = tabs[name];
		if (!t) return;
		var d = t.details;
		var epoch = state.epoch;
		var refresh = t.pane.querySelector('.details-refresh');
		if (refresh) refresh.classList.add('busy');
		api('/api/table?catalog=' + encodeURIComponent(d.db) + '&schema=' + encodeURIComponent(d.schema) + '&table=' + encodeURIComponent(d.table))
			.then(function (info) {
				if (epoch !== state.epoch || tabs[name] !== t) return;   // signed out or closed meanwhile
				d.info = info;
				renderTableDetails(name, info, null);
			}, function (e) {
				if (epoch !== state.epoch || tabs[name] !== t) return;
				renderTableDetails(name, d.info, e.status === 404 ? 'This ' + (d.info && d.info.type === 'VIEW' ? 'view' : 'table') + ' does not exist any more.' : e.message);
			});
	}

	function formatInstant(iso) {
		if (!iso) return '';
		var d = new Date(iso);
		return isNaN(d) ? iso : d.toLocaleString([], { year: 'numeric', month: 'short', day: '2-digit', hour: '2-digit', minute: '2-digit' });
	}

	function notRecorded() {
		return el('span', { class: 'muted', text: 'Not recorded', title: 'OpenCanard records this for tables created or changed through it; DuckDB itself does not keep it.' });
	}

	function renderTableDetails(name, info, error) {
		var t = tabs[name];
		var d = t.details;
		var pane = t.pane;
		pane.textContent = '';
		var isView = info ? info.type === 'VIEW' : false;
		var title = info ? info.name : d.table;

		var refresh = el('button', { class: 'icon-btn details-refresh', type: 'button', title: 'Reload details', 'aria-label': 'Reload details' }, [icon('i-refresh')]);
		refresh.addEventListener('click', function () { loadTableDetails(name); });
		var select = el('button', { class: 'btn small', type: 'button', title: 'Select rows from ' + title }, [icon('i-play'), document.createTextNode('Select rows')]);
		select.addEventListener('click', function () {
			// runs in the Shell tab used last, as the play button of the tree does
			openTable(info ? info.catalog : d.db, info ? info.schema : d.schema, title, d.multiDb);
		});
		var head = el('div', { class: 'dialog-head' }, [
			el('h2', { text: title }),
			el('span', { class: 'dialog-sub', text: info ? (isView ? 'View' : 'Table') : '' }),
			el('span', { class: 'bar-spacer' }),
			select,
			refresh
		]);
		var body = el('div', { class: 'page-body' }, [head]);
		if (error) body.appendChild(el('p', { class: 'form-error', role: 'alert', text: error }));
		pane.appendChild(body);

		if (!info) {
			if (!error) body.appendChild(el('div', { class: 'queries-empty', text: 'Loading…' }));
			return;
		}

		function fact(label, value) {
			return [el('dt', { text: label }), el('dd', {}, [typeof value === 'string' ? document.createTextNode(value) : value])];
		}
		var created = info.createdAt ? el('span', { text: formatInstant(info.createdAt), title: info.createdAt }) : notRecorded();
		var modified = info.modifiedAt
			? el('span', { title: info.modifiedAt }, [document.createTextNode(formatInstant(info.modifiedAt)), el('span', { class: 'muted', text: info.modifiedBy ? ' by ' + info.modifiedBy : '' })])
			: notRecorded();
		var facts = el('dl', { class: 'table-facts' });
		[].concat(
			fact('Schema', el('span', { class: 'mono', text: info.catalog + '.' + info.schema })),
			fact('Creator', info.createdBy ? el('span', { text: info.createdBy }) : notRecorded()),
			fact('Created', created),
			fact('Last modified', modified),
			fact('Description', info.comment ? el('span', { class: 'pre-wrap', text: info.comment }) : el('span', { class: 'muted', text: 'No description. Add one with COMMENT ON ' + (isView ? 'VIEW' : 'TABLE') + '.' }))
		).forEach(function (n) { facts.appendChild(n); });
		body.appendChild(facts);

		body.appendChild(el('h3', { class: 'details-h3', text: 'Columns' }, [el('span', { class: 'dialog-sub', text: '  ' + plural(info.columns.length, 'column') })]));
		var tbody = el('tbody');
		info.columns.forEach(function (c, i) {
			var nameCell = el('td', { class: 'c-name' }, [c.primaryKey ? icon('i-key', 'pk') : null, document.createTextNode(c.name)]);
			if (c.primaryKey) nameCell.title = 'Primary key';
			var type = el('td', { class: 'c-type', text: c.type + (c.nullable ? '' : ' NOT NULL') });
			if (c.default) type.title = 'DEFAULT ' + c.default;
			var desc = el('td', { class: 'c-desc' + (c.comment ? '' : ' muted'), text: c.comment || '—' });
			tbody.appendChild(el('tr', {}, [el('td', { class: 'c-pos num', text: String(i + 1) }), nameCell, type, desc]));
		});
		var headRow = el('tr', {}, [el('th', { class: 'w-pos num', text: '#' }), el('th', { class: 'w-name', text: 'Name' }), el('th', { class: 'w-type', text: 'Type' }), el('th', { text: 'Description' })]);
		body.appendChild(el('div', { class: 'queries-list' }, [
			info.columns.length
				? el('table', { class: 'grid queries table-columns' }, [el('thead', {}, [headRow]), tbody])
				: el('div', { class: 'queries-empty', text: 'No columns.' })
		]));
	}

	function showNotice(id, message) {
		var box = $(id);
		box.textContent = message || '';
		box.hidden = !message;
	}

	function adminError(e) { return e.status === 403 ? 'Only admins can do this.' : e.message; }

	function roleTag(name) { return el('span', { class: 'role-tag' + (name === 'admin' ? ' admin' : ''), text: name }); }

	/** Checkboxes for every role into a fieldset, keeping its legend. locked: names that cannot be unticked. */
	function rolePicker(fieldset, roles, checked, locked, withDescription) {
		Array.prototype.slice.call(fieldset.querySelectorAll('.role-check, .role-empty')).forEach(function (n) { n.remove(); });
		if (roles.length === 0) {
			fieldset.appendChild(el('span', { class: 'help role-empty', text: 'No roles yet.' }));
			return;
		}
		roles.forEach(function (r) {
			var box = el('input', { type: 'checkbox', value: r.name });
			box.checked = checked.indexOf(r.name) >= 0;
			var label = el('label', { class: 'role-check', title: r.description || '' }, [box, document.createTextNode(r.name)]);
			if (locked && locked[r.name]) {
				box.disabled = true;
				label.title = locked[r.name];
			}
			if (withDescription && r.description) label.appendChild(el('span', { class: 'desc', text: '— ' + r.description }));
			fieldset.appendChild(label);
		});
	}

	function pickedRoles(fieldset) {
		return Array.prototype.slice.call(fieldset.querySelectorAll('input[type=checkbox]'))
			.filter(function (b) { return b.checked; }).map(function (b) { return b.value; });
	}

	function loadRoleList() {
		return Promise.all([api('/management/roles'), api('/management/privileges')]).then(function (r) {
			state.roles = r[0] || [];
			state.privileges = r[1] || [];
			return state.roles;
		});
	}

	function privTag(name, inheritedFrom) {
		var tag = el('span', { class: 'priv-tag' + (inheritedFrom ? ' inherited' : ''), text: name });
		tag.title = inheritedFrom ? 'Granted through the role ' + inheritedFrom : 'Granted to the user';
		return tag;
	}

	/** Roles of the user (from state.roles) that grant the privilege. */
	function rolesGranting(u, privilege) {
		return state.roles.filter(function (r) {
			return (u.roles || []).indexOf(r.name) >= 0 && (r.privileges || []).indexOf(privilege) >= 0;
		}).map(function (r) { return r.name; });
	}

	// ----- users -----

	var deleteUserDialog = $('deleteUserDialog');
	var userRolesDialog = $('userRolesDialog');
	var deletingUser = null;
	var editingUser = null;

	function loadUsers() {
		var btn = $('usersRefresh');
		var epoch = state.epoch;
		btn.classList.add('busy');
		return Promise.all([api('/management/users'), loadRoleList()]).then(function (r) {
			if (epoch !== state.epoch) return;
			state.users = r[0] || [];
			renderUsers();
			var keep = pickedRoles($('nuRoles'));
			rolePicker($('nuRoles'), state.roles, keep.length ? keep : ['user']);
		}, function (e) {
			if (epoch !== state.epoch) return;
			showFormError('usersError', adminError(e));
		}).then(function () { btn.classList.remove('busy'); });
	}

	function formatCreated(text) {
		if (!text) return '';
		var d = new Date(text.replace(' ', 'T'));
		return isNaN(d) ? text : d.toLocaleString([], { year: 'numeric', month: 'short', day: '2-digit', hour: '2-digit', minute: '2-digit' });
	}

	function renderUsers() {
		var box = $('usersList');
		box.textContent = '';
		var users = state.users;
		$('usersCount').textContent = plural(users.length, 'user');
		if (users.length === 0) {
			box.appendChild(el('div', { class: 'queries-empty', text: 'No users.' }));
			return;
		}
		var head = el('tr');
		[['User', ''], ['Roles & privileges', 'w-role'], ['Database files', ''], ['Created', 'w-created'], ['', 'w-action']].forEach(function (c) {
			var th = el('th', { text: c[0] });
			if (c[1]) th.className = c[1];
			if (!c[0]) th.setAttribute('aria-label', 'Actions');
			head.appendChild(th);
		});
		var me = state.session ? state.session.username : null;
		var tbody = el('tbody');
		users.forEach(function (u) {
			var tr = el('tr');
			var name = el('td', { class: 'u-name', text: u.username });
			if (u.username === me) name.appendChild(el('span', { class: 'q-tag', text: 'you' }));
			tr.appendChild(name);
			var roles = el('td', { class: 'u-roles' });
			if (u.roles && u.roles.length) u.roles.forEach(function (r) { roles.appendChild(roleTag(r)); });
			else roles.appendChild(el('span', { class: 'help', text: 'none' }));
			(u.effectivePrivileges || []).forEach(function (p) {
				var direct = (u.privileges || []).indexOf(p) >= 0;
				roles.appendChild(privTag(p, direct ? null : rolesGranting(u, p).join(', ')));
			});
			tr.appendChild(roles);
			var isAdmin = u.roles && u.roles.indexOf('admin') >= 0;
			var files = u.databases && u.databases.length ? u.databases.join(', ') : (isAdmin ? 'metadata database' : '—');
			tr.appendChild(el('td', { class: 'u-files', text: files, title: files }));
			tr.appendChild(el('td', { text: formatCreated(u.created_at) }));
			var actions = el('td', { class: 'u-action' });
			var edit = el('button', { type: 'button', class: 'btn small', 'aria-label': 'Change the roles of ' + u.username }, [icon('i-shield'), document.createTextNode('Roles')]);
			edit.addEventListener('click', function () { openUserRoles(u); });
			actions.appendChild(edit);
			var grant = el('button', { type: 'button', class: 'btn small', 'aria-label': 'Grant privileges to ' + u.username }, [icon('i-key'), document.createTextNode('Privileges')]);
			grant.title = 'Grant or revoke privileges';
			grant.addEventListener('click', function () { openPrivileges({ kind: 'user', item: u }); });
			actions.appendChild(grant);
			var reset = el('button', { type: 'button', class: 'btn small', 'aria-label': 'Reset the password of ' + u.username }, [icon('i-key'), document.createTextNode('Password')]);
			if (u.username === me) {
				reset.disabled = true;
				reset.title = 'Change your own password in Options › Preferences';
			} else {
				reset.title = 'Set a new password for ' + u.username;
			}
			reset.addEventListener('click', function () { openResetPassword(u); });
			actions.appendChild(reset);
			// the built-in admin user cannot be deleted: no button at all
			if (!u['protected']) {
				var del = el('button', { type: 'button', class: 'btn small danger-outline', 'aria-label': 'Delete ' + u.username }, [icon('i-trash'), document.createTextNode('Delete')]);
				if (u.username === me) {
					del.disabled = true;
					del.title = 'You cannot delete your own account';
				}
				del.addEventListener('click', function () { openDeleteUser(u); });
				actions.appendChild(del);
			}
			tr.appendChild(actions);
			tbody.appendChild(tr);
		});
		box.appendChild(el('table', { class: 'grid users' }, [el('thead', {}, [head]), tbody]));
	}

	$('adminUsers').addEventListener('click', function () {
		closeMenus();
		if (openTab('users')) { $('nuName').focus(); return; }   // already open: keep what was typed
		$('newUserForm').reset();
		rolePicker($('nuRoles'), [], []);
		showFormError('usersError', '');
		showNotice('usersNotice', '');
		$('usersList').textContent = '';
		$('usersList').appendChild(el('div', { class: 'queries-empty', text: 'Loading…' }));
		$('nuName').focus();
		loadUsers();
	});
	$('usersRefresh').addEventListener('click', loadUsers);

	$('newUserForm').addEventListener('submit', function (event) {
		event.preventDefault();
		showFormError('usersError', '');
		showNotice('usersNotice', '');
		var body = { username: $('nuName').value.trim(), password: $('nuPass').value, roles: pickedRoles($('nuRoles')) };
		if (!body.username || !body.password) {
			showFormError('usersError', 'Type a user name and a password.');
			(body.username ? $('nuPass') : $('nuName')).focus();
			return;
		}
		if (body.roles.length === 0) {
			showFormError('usersError', 'Choose at least one role.');
			return;
		}
		var btn = $('nuCreate');
		btn.disabled = true;
		api('/management/users', { method: 'POST', body: body }).then(function (created) {
			$('newUserForm').reset();
			rolePicker($('nuRoles'), state.roles, ['user']);
			showNotice('usersNotice', 'User "' + created.username + '" created with ' + (created.roles.length === 1 ? 'role ' : 'roles ') + created.roles.join(', ') + '.');
			$('nuName').focus();
			return loadUsers();
		}, function (e) {
			showFormError('usersError', adminError(e));
		}).then(function () { btn.disabled = false; });
	});

	function openUserRoles(u) {
		editingUser = u;
		showFormError('userRolesError', '');
		$('userRolesTitle').textContent = 'Roles of ' + u.username;
		var me = state.session ? state.session.username : null;
		var locked = {};
		var note = '';
		if (u['protected']) {
			locked.admin = 'The built-in admin user always keeps the role admin';
			note = 'This is the built-in admin user: it always keeps the role admin.';
		} else if (u.username === me && u.roles.indexOf('admin') >= 0) {
			locked.admin = 'You cannot remove the role admin from your own account';
			note = 'You cannot remove the role admin from your own account.';
		}
		$('userRolesNote').textContent = note;
		$('userRolesNote').hidden = !note;
		rolePicker($('urRoles'), state.roles, u.roles || [], locked, true);
		$('userRolesSave').disabled = false;
		userRolesDialog.showModal();
		var first = $('urRoles').querySelector('input:not(:disabled)');
		if (first) first.focus();
	}

	$('userRolesCancel').addEventListener('click', function () { userRolesDialog.close(); });
	$('userRolesForm').addEventListener('submit', function (event) {
		event.preventDefault();
		if (!editingUser) return;
		var roles = pickedRoles($('urRoles'));
		if (roles.length === 0) {
			showFormError('userRolesError', 'A user needs at least one role.');
			return;
		}
		var save = $('userRolesSave');
		save.disabled = true;
		var name = editingUser.username;
		api('/management/users/' + encodeURIComponent(name) + '/roles', { method: 'PUT', body: { roles: roles } }).then(function (done) {
			userRolesDialog.close();
			showFormError('usersError', '');
			showNotice('usersNotice', 'Roles of "' + name + '": ' + done.roles.join(', ') + '.');
			return loadUsers();
		}, function (e) {
			showFormError('userRolesError', adminError(e));
			save.disabled = false;
		});
	});

	function openDeleteUser(u) {
		deletingUser = u;
		showFormError('deleteUserError', '');
		$('deleteUserTitle').textContent = 'Delete ' + u.username;
		var files = u.databases || [];
		$('deleteUserText').textContent = 'Delete the user "' + u.username + '"? Its roles and external sources are removed' +
			(files.length ? ' and these database files are deleted from the data folder. This cannot be undone:' : '. This cannot be undone.');
		var list = $('deleteUserFiles');
		list.textContent = '';
		files.forEach(function (f) { list.appendChild(el('li', { text: f })); });
		$('deleteUserConfirm').disabled = false;
		deleteUserDialog.showModal();
		$('deleteUserCancel').focus();
	}

	$('deleteUserCancel').addEventListener('click', function () { deleteUserDialog.close(); });
	$('deleteUserForm').addEventListener('submit', function (event) {
		event.preventDefault();
		if (!deletingUser) return;
		var confirm = $('deleteUserConfirm');
		confirm.disabled = true;
		var name = deletingUser.username;
		api('/management/users/' + encodeURIComponent(name), { method: 'DELETE' }).then(function (done) {
			deleteUserDialog.close();
			var removed = done && done.removedFiles ? done.removedFiles : [];
			showFormError('usersError', '');
			showNotice('usersNotice', 'User "' + name + '" deleted' + (removed.length ? ', removed ' + removed.join(', ') + '.' : '.'));
			return loadUsers();
		}, function (e) {
			showFormError('deleteUserError', adminError(e));
			confirm.disabled = false;
		});
	});

	// ----- Options › TPCH Generator (#49) -----

	var tpchDialog = $('tpchDialog');
	var tpch = { status: null, running: false, queryId: null, checking: null };

	/** Asks the server whether the generator is available (tpch loaded, not read-only, not an admin) and why not. */
	function refreshTpch() {
		if (!state.session) return Promise.resolve();
		if (tpch.checking) return tpch.checking;
		var epoch = state.epoch;
		tpch.checking = api('/api/tpch').then(function (status) {
			if (epoch !== state.epoch) return;
			tpch.status = status;
			renderTpchItem();
		}, function (e) {
			if (epoch !== state.epoch) return;
			tpch.status = { available: false, reason: e.message, databases: [] };
			renderTpchItem();
		}).then(function () { tpch.checking = null; });
		return tpch.checking;
	}

	function renderTpchItem() {
		var st = tpch.status;
		var on = !!(st && st.available);
		var item = $('optTpch');
		item.setAttribute('aria-disabled', on ? 'false' : 'true');
		item.title = on ? 'Fill one of your databases with TPC-H tables' : (st && st.reason) || '';
		$('optTpchNote').textContent = on ? '' : (st ? st.reason || 'Not available' : 'Checking…');
	}

	$('optTpch').addEventListener('click', function () {
		if ($('optTpch').getAttribute('aria-disabled') === 'true') return;   // the note under it says why
		closeMenus();
		openTpch();
	});

	function openTpch() {
		var st = tpch.status;
		showFormError('tpchError', '');
		if (!tpch.running) {
			$('tpchResult').hidden = true;
			$('tpchResult').textContent = '';
			$('tpchReplace').checked = false;
		}
		var select = $('tpchDb');
		var keep = select.value;
		select.textContent = '';
		(st.databases || []).forEach(function (db) {
			select.appendChild(el('option', { value: db.name, text: db.name }));
		});
		if (keep && (st.databases || []).some(function (db) { return db.name === keep; })) select.value = keep;
		if (!$('tpchSchema').value.trim()) $('tpchSchema').value = st.defaultSchema || 'tpch';
		$('tpchSf').max = String(st.maxScaleFactor);
		renderTpchForm();
		tpchDialog.showModal();
		(tpch.running ? $('tpchKill') : $('tpchDb')).focus();
	}

	/** About 250 MB on disk per unit of scale factor. */
	function tpchSize(sf) {
		var mb = sf * 250;
		if (mb < 1) return 'less than 1 MB';
		if (mb < 1000) return '≈ ' + Math.round(mb) + ' MB';
		return '≈ ' + (mb / 1000).toLocaleString('en-US', { maximumFractionDigits: 1 }) + ' GB';
	}

	function renderTpchForm() {
		var st = tpch.status || {};
		var raw = $('tpchSf').value.trim();
		var sf = Number(raw);
		var max = st.maxScaleFactor;
		var size;
		if (raw === '' || isNaN(sf) || sf < 0) size = 'A number: 0 creates the empty tables, 1 is about 250 MB.';
		else if (sf === 0) size = 'Empty tables only.';
		else size = tpchSize(sf) + ' on disk.';
		$('tpchSize').textContent = size + ' At most ' + max + ' (set by an admin).';

		var db = null;
		(st.databases || []).forEach(function (d) { if (d.name === $('tpchDb').value) db = d; });
		var schema = $('tpchSchema').value.trim();
		var existing = db && db.existing && db.existing[schema] ? db.existing[schema] : [];
		$('tpchExisting').hidden = existing.length === 0;
		$('tpchExistingText').textContent = existing.length
			? 'TPC-H tables are already in ' + db.name + '.' + schema + ': ' + existing.join(', ') + '. dbgen does not clear them.'
			: '';

		var busy = tpch.running;
		['tpchDb', 'tpchSchema', 'tpchSf', 'tpchReplace'].forEach(function (id) { $(id).disabled = busy; });
		$('tpchGenerate').disabled = busy || (existing.length > 0 && !$('tpchReplace').checked);
		$('tpchGenerate').lastChild.textContent = busy ? 'Generating…' : 'Generate';
		$('tpchKill').hidden = !busy;
	}

	['tpchDb', 'tpchSchema', 'tpchSf', 'tpchReplace'].forEach(function (id) {
		$(id).addEventListener('input', renderTpchForm);
		$(id).addEventListener('change', renderTpchForm);
	});
	$('tpchClose').addEventListener('click', function () { tpchDialog.close(); });

	$('tpchKill').addEventListener('click', function () {
		if (!tpch.running || !tpch.queryId) return;
		$('tpchKill').disabled = true;
		killQuery(tpch.queryId).catch(function () { /* it finished meanwhile */ }).then(function () { $('tpchKill').disabled = false; });
	});

	$('tpchForm').addEventListener('submit', function (event) {
		event.preventDefault();
		if (tpch.running) return;
		showFormError('tpchError', '');
		$('tpchResult').hidden = true;
		var st = tpch.status || {};
		var catalog = $('tpchDb').value;
		var schema = $('tpchSchema').value.trim() || st.defaultSchema || 'tpch';
		var raw = $('tpchSf').value.trim();
		var sf = Number(raw);
		if (!catalog) { showFormError('tpchError', 'Choose the database to fill.'); return; }
		if (!/^[A-Za-z_][A-Za-z0-9_]{0,62}$/.test(schema)) {
			showFormError('tpchError', 'The schema may only have letters, digits and _, and must not start with a digit.');
			$('tpchSchema').focus();
			return;
		}
		if (raw === '' || isNaN(sf) || sf < 0 || sf > st.maxScaleFactor) {
			showFormError('tpchError', 'Type a scale factor between 0 and ' + st.maxScaleFactor + '.');
			$('tpchSf').focus();
			return;
		}
		var epoch = state.epoch;
		tpch.running = true;
		tpch.queryId = newQueryId();
		renderTpchForm();
		var started = Date.now();
		var body = { catalog: catalog, schema: schema, scaleFactor: raw, replace: $('tpchReplace').checked, queryId: tpch.queryId };
		api('/api/tpch', { method: 'POST', body: body }).then(function (done) {
			if (epoch !== state.epoch) return;
			var box = $('tpchResult');
			box.textContent = '';
			var secs = ((done.elapsedMs != null ? done.elapsedMs : Date.now() - started) / 1000).toLocaleString('en-US', { maximumFractionDigits: 1 });
			box.appendChild(el('p', { text: 'Generated scale factor ' + done.scaleFactor + ' in ' + done.catalog + '.' + done.schema + ' in ' + secs + ' s.' }));
			var list = el('ul', { class: 'tpch-rows' });
			(done.tables || []).forEach(function (t) {
				list.appendChild(el('li', {}, [document.createTextNode(t.name + ' '), el('span', { text: Number(t.rows).toLocaleString('en-US') + ' rows' })]));
			});
			box.appendChild(list);
			box.hidden = false;
			$('tpchReplace').checked = false;
		}, function (e) {
			if (epoch !== state.epoch) return;
			var message = e.data && e.data.cancelled ? 'The generation was cancelled.' : e.message;
			if (e.status === 403) message = 'Not available: ' + e.message;
			showFormError('tpchError', message);
		}).then(function () {
			if (epoch !== state.epoch) return;
			tpch.running = false;
			tpch.queryId = null;
			// the tables are new or changed: the structure tree and the existing tables of the pop-up
			loadCatalog();
			return refreshTpch().then(function () { renderTpchForm(); });
		});
	});

	// ----- Options › Preferences (#45): change your password, appearance -----

	var prefsDialog = $('prefsDialog');
	var PREFS_TABS = [{ tab: 'prefsTabPassword', panel: 'prefsPassword' }, { tab: 'prefsTabAppearance', panel: 'prefsAppearance' }];

	function selectPrefsTab(tabId, focus) {
		PREFS_TABS.forEach(function (t) {
			var on = t.tab === tabId;
			$(t.tab).setAttribute('aria-selected', on ? 'true' : 'false');
			$(t.tab).tabIndex = on ? 0 : -1;
			$(t.panel).hidden = !on;
		});
		if (focus) $(tabId).focus();
	}

	PREFS_TABS.forEach(function (t, i) {
		$(t.tab).addEventListener('click', function () { selectPrefsTab(t.tab); });
		$(t.tab).addEventListener('keydown', function (event) {
			if (event.key !== 'ArrowLeft' && event.key !== 'ArrowRight') return;
			var next = PREFS_TABS[(i + (event.key === 'ArrowRight' ? 1 : PREFS_TABS.length - 1)) % PREFS_TABS.length];
			selectPrefsTab(next.tab, true);
			event.preventDefault();
		});
	});

	function resetPasswordForm() {
		$('prefsPassword').reset();
		$('pwUser').value = state.session ? state.session.username : '';
		showFormError('pwError', '');
		showNotice('pwNotice', '');
		$('pwSave').disabled = false;
	}

	$('optPreferences').addEventListener('click', function () {
		closeMenus();
		resetPasswordForm();
		syncThemePicker();
		selectPrefsTab('prefsTabPassword');
		prefsDialog.showModal();
		$('pwCurrent').focus();
	});

	Array.prototype.forEach.call(document.querySelectorAll('#prefsDialog .prefs-close'), function (b) {
		b.addEventListener('click', function () { prefsDialog.close(); });
	});
	// never leave passwords in the form once the dialog is closed (Escape, Close or the backdrop)
	prefsDialog.addEventListener('close', function () { $('prefsPassword').reset(); });

	$('prefsPassword').addEventListener('submit', function (event) {
		event.preventDefault();
		showFormError('pwError', '');
		showNotice('pwNotice', '');
		var current = $('pwCurrent').value;
		var next = $('pwNew').value;
		if (!current) {
			showFormError('pwError', 'Type your current password.');
			$('pwCurrent').focus();
			return;
		}
		if (!next) {
			showFormError('pwError', 'Type the new password.');
			$('pwNew').focus();
			return;
		}
		if (next !== $('pwConfirm').value) {
			showFormError('pwError', 'The two new passwords are not the same.');
			$('pwConfirm').focus();
			return;
		}
		if (next === current) {
			showFormError('pwError', 'The new password must be different from the current one.');
			$('pwNew').focus();
			return;
		}
		var save = $('pwSave');
		save.disabled = true;
		var epoch = state.epoch;
		api('/api/me/password', { method: 'PUT', body: { currentPassword: current, newPassword: next } }).then(function (data) {
			if (epoch !== state.epoch) return;
			// the old token stopped working with the change: keep this session on the new one
			if (data && data.token) {
				state.token = data.token;
				tokenStore(data.token);
			}
			$('prefsPassword').reset();
			$('pwUser').value = state.session ? state.session.username : '';
			showNotice('pwNotice', 'Password changed. Use it the next time you sign in.');
			save.disabled = false;
		}, function (e) {
			if (epoch !== state.epoch) return;
			showFormError('pwError', e.status === 403 ? 'The current password is wrong.' : e.message);
			save.disabled = false;
			if (e.status === 403) { $('pwCurrent').select(); $('pwCurrent').focus(); }
		});
	});

	// ----- reset the password of a user (#45) -----

	var resetPasswordDialog = $('resetPasswordDialog');
	var resettingUser = null;

	function openResetPassword(u) {
		resettingUser = u;
		$('resetPasswordForm').reset();
		showFormError('resetPasswordError', '');
		$('resetPasswordTitle').textContent = 'Reset the password of ' + u.username;
		$('resetPasswordSave').disabled = false;
		resetPasswordDialog.showModal();
		$('rpNew').focus();
	}

	$('resetPasswordCancel').addEventListener('click', function () { resetPasswordDialog.close(); });
	$('resetPasswordForm').addEventListener('submit', function (event) {
		event.preventDefault();
		if (!resettingUser) return;
		var pw = $('rpNew').value;
		if (!pw) {
			showFormError('resetPasswordError', 'Type the new password.');
			$('rpNew').focus();
			return;
		}
		if (pw !== $('rpConfirm').value) {
			showFormError('resetPasswordError', 'The two passwords are not the same.');
			$('rpConfirm').focus();
			return;
		}
		var save = $('resetPasswordSave');
		save.disabled = true;
		var name = resettingUser.username;
		api('/management/users/' + encodeURIComponent(name) + '/password', { method: 'PUT', body: { password: pw } }).then(function () {
			resetPasswordDialog.close();
			$('resetPasswordForm').reset();
			showFormError('usersError', '');
			showNotice('usersNotice', 'Password of "' + name + '" reset. Their open sessions have ended.');
		}, function (e) {
			showFormError('resetPasswordError', adminError(e));
			save.disabled = false;
		});
	});

	// ----- roles -----

	var deleteRoleDialog = $('deleteRoleDialog');
	var editingRole = null;     // role being changed in the form, or null when creating
	var deletingRole = null;

	function loadRoles() {
		var btn = $('rolesRefresh');
		var epoch = state.epoch;
		btn.classList.add('busy');
		return loadRoleList().then(function () {
			if (epoch !== state.epoch) return;
			renderRoles();
		}, function (e) {
			if (epoch !== state.epoch) return;
			showFormError('rolesError', adminError(e));
		}).then(function () { btn.classList.remove('busy'); });
	}

	function renderRoles() {
		var box = $('rolesList');
		box.textContent = '';
		var roles = state.roles;
		$('rolesCount').textContent = plural(roles.length, 'role');
		if (roles.length === 0) {
			box.appendChild(el('div', { class: 'queries-empty', text: 'No roles.' }));
			return;
		}
		var head = el('tr');
		[['Role', 'w-name'], ['Description', ''], ['Users', 'w-users'], ['', 'w-action']].forEach(function (c) {
			var th = el('th', { text: c[0] });
			if (c[1]) th.className = c[1];
			if (!c[0]) th.setAttribute('aria-label', 'Actions');
			head.appendChild(th);
		});
		var tbody = el('tbody');
		roles.forEach(function (r) {
			var tr = el('tr', { class: editingRole && editingRole.name === r.name ? 'is-editing' : '' });
			var name = el('td', { class: 'r-name' }, [roleTag(r.name)]);
			if (r.builtIn) name.appendChild(el('span', { class: 'q-tag', text: 'built-in' }));
			tr.appendChild(name);
			var desc = el('td', { class: 'r-desc', text: r.description || '' });
			if (r.privileges && r.privileges.length) {
				desc.appendChild(el('br'));
				r.privileges.forEach(function (p) { desc.appendChild(privTag(p)); });
			}
			tr.appendChild(desc);
			tr.appendChild(el('td', { class: 'r-users', text: String(r.users) }));
			var actions = el('td', { class: 'r-action' });
			var edit = el('button', { type: 'button', class: 'btn small', 'aria-label': 'Change ' + r.name }, [icon('i-edit'), document.createTextNode('Edit')]);
			edit.addEventListener('click', function () { editRole(r); });
			actions.appendChild(edit);
			var grant = el('button', { type: 'button', class: 'btn small', 'aria-label': 'Grant privileges to the role ' + r.name }, [icon('i-key'), document.createTextNode('Privileges')]);
			grant.title = 'Grant or revoke privileges';
			grant.addEventListener('click', function () { openPrivileges({ kind: 'role', item: r }); });
			actions.appendChild(grant);
			if (!r.builtIn) {
				var del = el('button', { type: 'button', class: 'btn small danger-outline', 'aria-label': 'Delete ' + r.name }, [icon('i-trash'), document.createTextNode('Delete')]);
				del.addEventListener('click', function () { openDeleteRole(r); });
				actions.appendChild(del);
			}
			tr.appendChild(actions);
			tbody.appendChild(tr);
		});
		box.appendChild(el('table', { class: 'grid roles' }, [el('thead', {}, [head]), tbody]));
	}

	function editRole(r) {
		editingRole = r;
		showFormError('rolesError', '');
		showNotice('rolesNotice', '');
		$('roName').value = r ? r.name : '';
		$('roName').disabled = !!(r && r.builtIn);
		$('roDesc').value = r ? r.description || '' : '';
		$('roSave').lastChild.textContent = r ? 'Save changes' : 'Create role';
		$('roSave').firstChild.querySelector('use').setAttribute('href', r ? '#i-edit' : '#i-plus');
		$('roCancelEdit').hidden = !r;
		$('roHelp').textContent = !r ? "Letters, digits, '_', '-' and '.', up to 64 characters."
			: r.builtIn ? 'Built-in role: only its description can change.'
			: 'Renaming keeps the role on the ' + plural(r.users, 'user') + ' that have it.';
		renderRoles();
		(r && r.builtIn ? $('roDesc') : $('roName')).focus();
	}

	$('adminRoles').addEventListener('click', function () {
		closeMenus();
		if (openTab('roles')) { (editingRole && editingRole.builtIn ? $('roDesc') : $('roName')).focus(); return; }
		editingRole = null;
		$('roleForm').reset();
		showFormError('rolesError', '');
		showNotice('rolesNotice', '');
		editRole(null);
		$('rolesList').textContent = '';
		$('rolesList').appendChild(el('div', { class: 'queries-empty', text: 'Loading…' }));
		$('roName').focus();
		loadRoles();
	});
	$('rolesRefresh').addEventListener('click', loadRoles);
	$('roCancelEdit').addEventListener('click', function () { editRole(null); });

	$('roleForm').addEventListener('submit', function (event) {
		event.preventDefault();
		showFormError('rolesError', '');
		showNotice('rolesNotice', '');
		var body = { name: $('roName').value.trim(), description: $('roDesc').value.trim() };
		if (!body.name) {
			showFormError('rolesError', 'Type a name for the role.');
			$('roName').focus();
			return;
		}
		var was = editingRole;
		var btn = $('roSave');
		btn.disabled = true;
		var request = was
			? api('/management/roles/' + encodeURIComponent(was.name), { method: 'PUT', body: body })
			: api('/management/roles', { method: 'POST', body: body });
		request.then(function (saved) {
			var message = !was ? 'Role "' + saved.name + '" created.'
				: was.name !== saved.name ? 'Role "' + was.name + '" renamed to "' + saved.name + '".'
				: 'Role "' + saved.name + '" saved.';
			editRole(null);
			$('roleForm').reset();
			showNotice('rolesNotice', message);
			return loadRoles();
		}, function (e) {
			showFormError('rolesError', adminError(e));
		}).then(function () { btn.disabled = false; });
	});

	function openDeleteRole(r) {
		deletingRole = r;
		showFormError('deleteRoleError', '');
		$('deleteRoleTitle').textContent = 'Delete ' + r.name;
		$('deleteRoleText').textContent = 'Delete the role "' + r.name + '"?' +
			(r.users ? ' It is removed from the ' + plural(r.users, 'user') + ' that have it.' : ' No user has it.');
		$('deleteRoleConfirm').disabled = false;
		deleteRoleDialog.showModal();
		$('deleteRoleCancel').focus();
	}

	$('deleteRoleCancel').addEventListener('click', function () { deleteRoleDialog.close(); });
	$('deleteRoleForm').addEventListener('submit', function (event) {
		event.preventDefault();
		if (!deletingRole) return;
		var confirm = $('deleteRoleConfirm');
		confirm.disabled = true;
		var name = deletingRole.name;
		api('/management/roles/' + encodeURIComponent(name), { method: 'DELETE' }).then(function () {
			deleteRoleDialog.close();
			if (editingRole && editingRole.name === name) editRole(null);
			showFormError('rolesError', '');
			showNotice('rolesNotice', 'Role "' + name + '" deleted.');
			return loadRoles();
		}, function (e) {
			showFormError('deleteRoleError', adminError(e));
			confirm.disabled = false;
		});
	});

	// ----- privileges (of a user or a role) -----

	var privilegesDialog = $('privilegesDialog');
	var editingPrivileges = null;   // { kind: 'user' | 'role', item: user or role }

	function openPrivileges(target) {
		editingPrivileges = target;
		var isUser = target.kind === 'user';
		var name = isUser ? target.item.username : target.item.name;
		var granted = target.item.privileges || [];
		showFormError('privilegesError', '');
		$('privilegesTitle').textContent = 'Privileges of ' + (isUser ? '' : 'the role ') + name;
		var box = $('pvList');
		Array.prototype.slice.call(box.querySelectorAll('.role-check, .role-empty')).forEach(function (n) { n.remove(); });
		if (state.privileges.length === 0) box.appendChild(el('span', { class: 'help role-empty', text: 'No privileges available.' }));
		state.privileges.forEach(function (p) {
			var check = el('input', { type: 'checkbox', value: p.name });
			check.checked = granted.indexOf(p.name) >= 0;
			var label = el('label', { class: 'role-check', title: p.description || '' }, [check, document.createTextNode(p.name)]);
			if (p.description) label.appendChild(el('span', { class: 'desc', text: '— ' + p.description }));
			if (isUser) {
				var via = rolesGranting(target.item, p.name);
				if (via.length) label.appendChild(el('span', { class: 'via', text: ' (also granted through ' + (via.length === 1 ? 'the role ' : 'the roles ') + via.join(', ') + ')' }));
			}
			box.appendChild(label);
		});
		var note = '';
		if (isUser && (target.item.roles || []).indexOf('admin') >= 0) {
			note = name + ' is an admin and works on the metadata database: READ_ONLY is not applied to admins.';
		} else if (!isUser && target.item.name === 'admin') {
			note = 'Users with the role admin work on the metadata database: READ_ONLY is not applied to them.';
		} else if (!isUser) {
			note = 'Every user with the role ' + name + ' gets these privileges.';
		}
		$('privilegesNote').textContent = note;
		$('privilegesNote').hidden = !note;
		$('privilegesSave').disabled = state.privileges.length === 0;
		privilegesDialog.showModal();
		var first = box.querySelector('input');
		if (first) first.focus();
	}

	$('privilegesCancel').addEventListener('click', function () { privilegesDialog.close(); });
	$('privilegesForm').addEventListener('submit', function (event) {
		event.preventDefault();
		if (!editingPrivileges) return;
		var target = editingPrivileges;
		var isUser = target.kind === 'user';
		var name = isUser ? target.item.username : target.item.name;
		var before = target.item.privileges || [];
		var after = pickedRoles($('pvList'));
		var changes = [];
		after.forEach(function (p) { if (before.indexOf(p) < 0) changes.push({ privilege: p, method: 'PUT' }); });
		before.forEach(function (p) { if (after.indexOf(p) < 0) changes.push({ privilege: p, method: 'DELETE' }); });
		if (changes.length === 0) { privilegesDialog.close(); return; }
		var base = (isUser ? '/management/users/' : '/management/roles/') + encodeURIComponent(name) + '/privileges/';
		var save = $('privilegesSave');
		save.disabled = true;
		// one request per change, in order, so a failure leaves the earlier ones applied and is reported
		changes.reduce(function (p, c) {
			return p.then(function () { return api(base + encodeURIComponent(c.privilege), { method: c.method }); });
		}, Promise.resolve()).then(function () {
			privilegesDialog.close();
			var granted = changes.filter(function (c) { return c.method === 'PUT'; }).map(function (c) { return c.privilege; });
			var revoked = changes.filter(function (c) { return c.method === 'DELETE'; }).map(function (c) { return c.privilege; });
			var message = 'Privileges of ' + (isUser ? '"' : 'the role "') + name + '": ' +
				[granted.length ? 'granted ' + granted.join(', ') : '', revoked.length ? 'revoked ' + revoked.join(', ') : '']
					.filter(Boolean).join('; ') + '.';
			if (isUser) {
				showFormError('usersError', '');
				showNotice('usersNotice', message);
				return loadUsers();
			}
			showFormError('rolesError', '');
			showNotice('rolesNotice', message);
			return loadRoles();
		}, function (e) {
			showFormError('privilegesError', adminError(e));
			save.disabled = false;
			// refresh the lists behind the dialog: some changes may already be applied
			if (isUser) loadUsers(); else loadRoles();
		});
	});

	// ----- Options › Load Extensions (#41): every user. Users load in their own database (privilege
	// LOAD_EXTENSIONS) at every sign-in; admins load in the metadata database until the server restarts. -----

	var myExtList = [];
	var myExtBusy = {};
	var myExtAdmin = false;    // admins go through the management API, on the metadata database

	var MY_EXT_NOTE = {
		user: 'Tick Load to load an extension in your database now and every time you sign in. Only extensions an admin installed are listed. A change reopens your database, so it waits for your running queries to finish.',
		admin: 'You work on the metadata database. Tick Load to load an installed extension in it; it stays loaded until the server restarts (DuckDB cannot unload). Install or remove extensions in Administration › Install Extensions.'
	};

	/** An extension of /management/extensions in the shape of /api/extensions. */
	function adminExtension(x) {
		return { name: x.name, description: x.description, version: x.version, builtIn: x.builtIn, loaded: x.loaded, enabled: x.loaded };
	}

	function loadMyExtensions() {
		var btn = $('myExtRefresh');
		var epoch = state.epoch;
		myExtAdmin = !!(state.session && state.session.admin);
		$('myExtNote').textContent = MY_EXT_NOTE[myExtAdmin ? 'admin' : 'user'];
		btn.classList.add('busy');
		var call = myExtAdmin
			? api('/management/extensions').then(function (data) {
				return (data || []).filter(function (x) { return x.installed; }).map(adminExtension);
			})
			: api('/api/extensions').then(function (data) { return (data && data.extensions) || []; });
		return call.then(function (list) {
			if (epoch !== state.epoch) return;
			myExtList = list;
			renderMyExtensions();
		}, function (e) {
			if (epoch !== state.epoch) return;
			myExtList = [];
			var box = $('myExtList');
			box.textContent = '';
			$('myExtCount').textContent = '';
			if (e.status === 403) {
				// no privilege LOAD_EXTENSIONS: the server says so, where the list would be
				$('myExtNote').textContent = '';
				box.appendChild(el('div', { class: 'queries-empty', text: e.message }));
			} else {
				showFormError('myExtError', e.message);
			}
		}).then(function () { btn.classList.remove('busy'); });
	}

	function renderMyExtensions() {
		var list = $('myExtList');
		list.textContent = '';
		var on = myExtList.filter(function (x) { return x.enabled && !x.builtIn; }).length;
		$('myExtCount').textContent = plural(myExtList.length, 'installed extension') + ' · ' + on
			+ (myExtAdmin ? ' loaded in the metadata database' : ' loaded at sign-in');
		if (myExtList.length === 0) {
			list.appendChild(el('div', { class: 'queries-empty', text: myExtAdmin
				? 'No extension is installed yet. Install them in Administration › Install Extensions.'
				: 'No extension is installed yet. Ask an admin to install the ones you need.' }));
			return;
		}
		var head = el('tr');
		var cols = [['Load', 'w-check'], ['Extension', ''], ['Version', 'w-version']];
		if (!myExtAdmin) cols.push(['Now', 'w-loaded']);
		cols.forEach(function (c) {
			var th = el('th', { text: c[0] });
			if (c[1]) th.className = c[1];
			head.appendChild(th);
		});
		var tbody = el('tbody');
		myExtList.forEach(function (x) {
			var busy = !!myExtBusy[x.name];
			var tr = el('tr', { class: busy ? 'is-busy' : '' });
			var check = el('input', { type: 'checkbox', 'aria-label': (x.enabled ? 'Stop loading ' : 'Load ') + x.name });
			check.checked = !!x.enabled;
			// DuckDB cannot unload: in the metadata database a loaded extension stays until the server restarts
			check.disabled = busy || x.builtIn || (myExtAdmin && x.loaded);
			var status = busy ? (x.enabled ? 'Removing…' : 'Loading…') : x.builtIn ? 'Always'
				: myExtAdmin ? (x.loaded ? 'Loaded' : 'No') : x.enabled ? 'Yes' : 'No';
			var title = x.builtIn ? 'Built into DuckDB: always loaded'
				: myExtAdmin && x.loaded ? 'Loaded in the metadata database until the server restarts' : '';
			check.addEventListener('change', function () { toggleMyExtension(x, check.checked); });
			tr.appendChild(el('td', { class: 'e-check' }, [el('label', { title: title }, [check, el('span', { text: status })])]));
			var name = el('td', { class: 'e-name' }, [el('b', { text: x.name })]);
			if (x.builtIn) name.appendChild(el('span', { class: 'q-tag', text: 'built-in' }));
			if (x.description) name.appendChild(el('span', { class: 'desc', text: x.description }));
			tr.appendChild(name);
			tr.appendChild(el('td', { class: 'e-version', text: x.version || '—' }));
			if (!myExtAdmin) tr.appendChild(el('td', { class: 'e-loaded', text: x.loaded ? 'Loaded' : '—' }));
			tbody.appendChild(tr);
		});
		list.appendChild(el('table', { class: 'grid queries extensions' }, [el('thead', {}, [head]), tbody]));
	}

	function toggleMyExtension(x, load) {
		showFormError('myExtError', '');
		showNotice('myExtNotice', '');
		myExtBusy[x.name] = true;
		renderMyExtensions();
		var epoch = state.epoch;
		var admin = myExtAdmin;
		var call = admin
			? api('/management/extensions/' + encodeURIComponent(x.name) + '/load', { method: 'POST' }).then(adminExtension)
			: api('/api/extensions/' + encodeURIComponent(x.name), { method: load ? 'PUT' : 'DELETE' });
		call.then(function (updated) {
			if (epoch !== state.epoch) return;
			myExtList = myExtList.map(function (e) { return e.name === x.name ? updated : e; });
			var msg = admin ? x.name + ' is loaded in the metadata database until the server restarts.'
				: updated && updated.pending ? updated.pending
				: updated && updated.warning ? updated.warning
				: load ? x.name + ' is loaded, and will be every time you sign in.'
				: x.name + ' is no longer loaded.';
			showNotice('myExtNotice', msg);
		}, function (e) {
			if (epoch !== state.epoch) return;
			showFormError('myExtError', admin ? adminError(e) : e.message);
		}).then(function () {
			delete myExtBusy[x.name];
			if (epoch === state.epoch) renderMyExtensions();
		});
	}

	$('optLoadExt').addEventListener('click', function () {
		closeMenus();
		if (openTab('loadext')) return;   // already open: keep it as it is (its reload button reads it again)
		showFormError('myExtError', '');
		showNotice('myExtNotice', '');
		$('myExtCount').textContent = '';
		$('myExtList').textContent = '';
		$('myExtList').appendChild(el('div', { class: 'queries-empty', text: 'Loading…' }));
		loadMyExtensions();
	});
	$('myExtRefresh').addEventListener('click', loadMyExtensions);

	// ----- DuckDB extensions -----

	var extensionsList = [];
	var extensionsBusy = {};   // name -> true while an install / uninstall runs

	function loadExtensions() {
		var btn = $('extensionsRefresh');
		var epoch = state.epoch;
		btn.classList.add('busy');
		return api('/management/extensions').then(function (data) {
			if (epoch !== state.epoch) return;
			extensionsList = data || [];
			renderExtensions();
		}, function (e) {
			if (epoch !== state.epoch) return;
			$('extensionsList').textContent = '';
			showFormError('extensionsError', adminError(e));
		}).then(function () { btn.classList.remove('busy'); });
	}

	function renderExtensions() {
		var box = $('extensionsList');
		box.textContent = '';
		var filter = $('extensionsFilter').value.trim().toLowerCase();
		var shown = extensionsList.filter(function (x) {
			return !filter || x.name.toLowerCase().indexOf(filter) >= 0 || (x.description || '').toLowerCase().indexOf(filter) >= 0;
		});
		var installed = extensionsList.filter(function (x) { return x.installed; }).length;
		var loaded = extensionsList.filter(function (x) { return x.loaded; }).length;
		$('extensionsCount').textContent = plural(extensionsList.length, 'extension') + ' · ' + installed + ' installed · ' + loaded + ' loaded';
		if (shown.length === 0) {
			box.appendChild(el('div', { class: 'queries-empty', text: extensionsList.length ? 'No extension matches the filter.' : 'No extensions.' }));
			return;
		}
		var head = el('tr');
		[['Installed', 'w-check'], ['Extension', ''], ['Version', 'w-version'], ['Loaded', 'w-loaded'], ['Install path', 'w-path']].forEach(function (c) {
			var th = el('th', { text: c[0] });
			if (c[1]) th.className = c[1];
			head.appendChild(th);
		});
		var tbody = el('tbody');
		shown.forEach(function (x) {
			var busy = !!extensionsBusy[x.name];
			var tr = el('tr', { class: busy ? 'is-busy' : '' });

			var check = el('input', { type: 'checkbox', 'aria-label': (x.installed ? 'Uninstall ' : 'Install ') + x.name });
			check.checked = !!x.installed;
			check.disabled = busy || x.builtIn;
			var status = busy ? (x.installed ? 'Removing…' : 'Installing…') : x.builtIn ? 'Built in' : x.installed ? 'Yes' : 'No';
			var label = el('label', { title: x.builtIn ? 'Built into DuckDB: it cannot be uninstalled' : '' }, [check, el('span', { text: status })]);
			check.addEventListener('change', function () { toggleExtension(x, check.checked); });
			tr.appendChild(el('td', { class: 'e-check' }, [label]));

			var name = el('td', { class: 'e-name' }, [el('b', { text: x.name })]);
			if (x.builtIn) name.appendChild(el('span', { class: 'q-tag', text: 'built-in' }));
			if (x.description) name.appendChild(el('span', { class: 'desc', text: x.description }));
			tr.appendChild(name);
			tr.appendChild(el('td', { class: 'e-version', text: x.version || '—' }));
			// loading is done in Options › Load Extensions (#41); this page only shows it
			var loadedCell = el('td', { class: 'e-loaded', text: x.loaded ? 'Loaded' : '—' });
			tr.appendChild(loadedCell);
			var path = el('td', { class: 'e-path', text: x.installPath || (x.builtIn ? '(in DuckDB)' : '—') });
			if (x.installPath) path.title = x.installPath;
			tr.appendChild(path);
			tbody.appendChild(tr);
		});
		box.appendChild(el('table', { class: 'grid queries extensions' }, [el('thead', {}, [head]), tbody]));
	}

	function toggleExtension(x, install) {
		showFormError('extensionsError', '');
		showNotice('extensionsNotice', '');
		extensionsBusy[x.name] = true;
		renderExtensions();
		var epoch = state.epoch;
		api('/management/extensions/' + encodeURIComponent(x.name), { method: install ? 'PUT' : 'DELETE' }).then(function (updated) {
			if (epoch !== state.epoch) return;
			extensionsList = extensionsList.map(function (e) { return e.name === x.name ? updated : e; });
			var msg = install ? x.name + ' is installed.' : x.name + ' is uninstalled.';
			if (!install && updated && updated.loaded) msg += ' It stays loaded in databases that loaded it until they are closed.';
			showNotice('extensionsNotice', msg);
		}, function (e) {
			if (epoch !== state.epoch) return;
			showFormError('extensionsError', adminError(e));
		}).then(function () {
			delete extensionsBusy[x.name];
			if (epoch === state.epoch) renderExtensions();
		});
	}

	$('adminExtensions').addEventListener('click', function () {
		closeMenus();
		if (openTab('extensions')) { $('extensionsFilter').focus(); return; }
		showFormError('extensionsError', '');
		showNotice('extensionsNotice', '');
		$('extensionsFilter').value = '';
		$('extensionsList').textContent = '';
		$('extensionsList').appendChild(el('div', { class: 'queries-empty', text: 'Loading…' }));
		$('extensionsFilter').focus();
		loadExtensions();
	});
	$('extensionsRefresh').addEventListener('click', loadExtensions);
	$('extensionsFilter').addEventListener('input', renderExtensions);

	// ----- DuckDB settings (resource limits for every user) -----

	var settingsList = [];   // as last loaded from the server

	var SETTING_GROUPS = {
		DuckDB: 'DuckDB — each database',
		Queries: 'Queries — every user',
		'TPC-H': 'TPC-H — Options › TPCH Generator'
	};

	function settingHelp(s) {
		var parts = [s.description];
		if (s.source === 'properties') parts.push('Now ' + s.propertyValue + ' (' + s.property + ' in opencanard.properties).');
		else if (s.propertyValue) parts.push('Empty: ' + s.propertyValue + ' (' + s.property + ' in opencanard.properties).');
		else parts.push('Default: ' + s['default'] + '.');
		if (s.source === 'console' && s.updatedBy) {
			parts.push('Set by ' + s.updatedBy + (s.updatedAt ? ' on ' + s.updatedAt.slice(0, 16) : '') + '.');
		}
		return parts.join(' ');
	}

	function renderSettings() {
		var box = $('setFields');
		box.textContent = '';
		var groups = {};
		settingsList.forEach(function (s) {
			if (!groups[s.group]) {
				var fs = el('fieldset', { class: 'settings-group' }, [el('legend', { text: SETTING_GROUPS[s.group] || s.group })]);
				groups[s.group] = el('div', { class: 'fields' });
				fs.appendChild(groups[s.group]);
				box.appendChild(fs);
			}
			var id = 'set_' + s.name;
			var input = el('input', { id: id, name: s.name, spellcheck: 'false', autocomplete: 'off' });
			if (s.kind === 'INTEGER') {
				input.type = 'number';
				input.step = '1';
				input.min = String(s.min);
				input.max = String(s.max);
				input.inputMode = 'numeric';
			}
			input.value = s.value == null ? '' : s.value;
			input.placeholder = s.propertyValue || s['default'];
			var label = el('label', { for: id, text: s.label });
			if (s.source === 'console') label.appendChild(el('span', { class: 'q-tag', text: 'set' }));
			var help = el('span', { class: 'help', id: id + '_help', text: settingHelp(s) });
			input.setAttribute('aria-describedby', id + '_help');
			groups[s.group].appendChild(el('div', { class: 'field' + (s.kind === 'PATH' ? ' span2' : '') }, [label, input, help]));
		});
	}

	function loadSettings() {
		var epoch = state.epoch;
		return api('/management/settings').then(function (data) {
			if (epoch !== state.epoch) return;
			settingsList = (data && data.settings) || [];
			renderSettings();
			$('settingsSave').disabled = false;
			var first = $('setFields').querySelector('input');
			if (first) first.focus();
		}, function (e) {
			if (epoch !== state.epoch) return;
			$('setFields').textContent = '';
			showFormError('settingsError', adminError(e));
		});
	}

	$('adminSettings').addEventListener('click', function () {
		closeMenus();
		if (openTab('settings')) {   // already open: keep unsaved values
			var first = $('setFields').querySelector('input');
			if (first) first.focus();
			return;
		}
		showFormError('settingsError', '');
		showNotice('settingsNotice', '');
		$('settingsSave').disabled = true;
		$('setFields').textContent = '';
		$('setFields').appendChild(el('div', { class: 'queries-empty', text: 'Loading…' }));
		loadSettings();
	});

	$('settingsForm').addEventListener('submit', function (event) {
		event.preventDefault();
		showFormError('settingsError', '');
		showNotice('settingsNotice', '');
		var values = {};
		var changed = 0;
		settingsList.forEach(function (s) {
			var input = $('set_' + s.name);
			if (!input) return;
			var now = input.value.trim();
			if (now !== (s.value == null ? '' : String(s.value))) {
				values[s.name] = now;
				changed++;
			}
		});
		if (changed === 0) {
			showNotice('settingsNotice', 'Nothing to save: no setting was changed.');
			return;
		}
		var save = $('settingsSave');
		save.disabled = true;
		api('/management/settings', { method: 'PUT', body: { values: values } }).then(function (data) {
			settingsList = (data && data.settings) || settingsList;
			renderSettings();
			var warnings = (data && data.warnings) || [];
			showNotice('settingsNotice', 'Saved ' + plural(changed, 'setting') + '. They apply now to every open database and to the next queries.'
				+ (warnings.length ? ' ' + warnings.join(' ') : ''));
			save.disabled = false;
		}, function (e) {
			showFormError('settingsError', adminError(e));
			save.disabled = false;
		});
	});

	[deleteUserDialog, userRolesDialog, deleteRoleDialog, privilegesDialog, resetPasswordDialog, prefsDialog, tpchDialog].forEach(function (d) {
		d.addEventListener('mousedown', function (event) { if (event.target === d) d.close(); });
	});

	// ---------- resizing ----------

	function drag(handle, onMove) {
		handle.addEventListener('pointerdown', function (event) {
			handle.setPointerCapture(event.pointerId);
			handle.classList.add('dragging');
			document.body.style.userSelect = 'none';
		});
		handle.addEventListener('pointermove', function (event) {
			if (handle.hasPointerCapture(event.pointerId)) onMove(event);
		});
		var stop = function (event) {
			if (handle.hasPointerCapture(event.pointerId)) handle.releasePointerCapture(event.pointerId);
			handle.classList.remove('dragging');
			document.body.style.userSelect = '';
		};
		handle.addEventListener('pointerup', stop);
		handle.addEventListener('pointercancel', stop);
	}

	function clamp(n, lo, hi) { return Math.max(lo, Math.min(hi, n)); }

	function setSide(px) {
		var max = Math.min(640, $('workspace').clientWidth - 320);
		$('workspace').style.setProperty('--side-width', clamp(px, 200, Math.max(200, max)) + 'px');
	}

	function setEditor(px) {
		var h = $('queryPane').getBoundingClientRect().height;
		$('queryPane').style.setProperty('--editor-height', clamp(px, 110, Math.max(110, h - 140)) + 'px');
	}

	function setStructure(px) {
		var h = $('side').getBoundingClientRect().height;
		$('side').style.setProperty('--structure-height', clamp(px, 120, Math.max(120, h - 110)) + 'px');
	}

	drag($('splitSide'), function (event) { setStructure(event.clientY - $('side').getBoundingClientRect().top); });
	$('splitSide').addEventListener('keydown', function (event) {
		var height = $('structure').getBoundingClientRect().height;
		if (event.key === 'ArrowUp') { setStructure(height - 24); event.preventDefault(); }
		if (event.key === 'ArrowDown') { setStructure(height + 24); event.preventDefault(); }
	});

	drag($('splitV'), function (event) { setSide(event.clientX - $('workspace').getBoundingClientRect().left); });
	drag($('splitH'), function (event) { setEditor(event.clientY - $('queryPane').getBoundingClientRect().top); });

	$('splitV').addEventListener('keydown', function (event) {
		var width = $('side').getBoundingClientRect().width;
		if (event.key === 'ArrowLeft') { setSide(width - 24); event.preventDefault(); }
		if (event.key === 'ArrowRight') { setSide(width + 24); event.preventDefault(); }
	});
	$('splitH').addEventListener('keydown', function (event) {
		var height = $('editorWrap').getBoundingClientRect().height;
		if (event.key === 'ArrowUp') { setEditor(height - 24); event.preventDefault(); }
		if (event.key === 'ArrowDown') { setEditor(height + 24); event.preventDefault(); }
	});

	// ---------- theme ----------

	// 'light' or 'dark' are kept in localStorage (oc.theme); without it the console follows the system setting.
	function applyTheme(theme) {
		if (theme === 'light' || theme === 'dark') document.documentElement.setAttribute('data-theme', theme);
		else document.documentElement.removeAttribute('data-theme');
	}

	function themePreference() {
		var t = store('oc.theme');
		return t === 'light' || t === 'dark' ? t : 'system';
	}

	function setTheme(theme) {
		applyTheme(theme);
		store('oc.theme', theme === 'light' || theme === 'dark' ? theme : null);
		syncThemePicker();
	}

	function syncThemePicker() {
		var pref = themePreference();
		Array.prototype.forEach.call(document.querySelectorAll('#themePicker input[name="theme"]'), function (r) {
			r.checked = r.value === pref;
		});
	}

	$('themeBtn').addEventListener('click', function () {
		var current = document.documentElement.getAttribute('data-theme') ||
			(window.matchMedia && window.matchMedia('(prefers-color-scheme: dark)').matches ? 'dark' : 'light');
		setTheme(current === 'dark' ? 'light' : 'dark');
	});

	$('themePicker').addEventListener('change', function (event) {
		if (event.target && event.target.name === 'theme') setTheme(event.target.value);
	});

	// ---------- start ----------

	applyTheme(store('oc.theme'));
	var saved = store('oc.sql');
	sqlBox.value = saved !== null && saved !== '' ? saved : 'SELECT * FROM information_schema.tables;\n';
	onEditorChange();

	state.token = tokenStore();
	if (state.token) {
		startApp().catch(function () { showLogin(); });
	} else {
		showLogin();
	}
})();
