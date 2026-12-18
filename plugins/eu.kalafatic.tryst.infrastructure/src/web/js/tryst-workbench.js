/*
 * TRYST EVO Workbench interaction layer.
 *
 * Consumes the canonical EVO Family design system (evo-ui/css/evo.css) and
 * adds the shared workbench interaction model to the TRYST web client:
 *   - theme + density persistence (standard / comfortable / compact)
 *   - collapsible navigation panels
 *   - resizable workbench panels (navigator, studio editor, workflow canvas,
 *     context inspector) with persisted sizes
 *   - context inspector fed by live TRYST runtime / environment / selection data
 *   - configurable data tables (sort, filter, column show/hide, column resize)
 *   - quick filter for the active view and list filters
 *
 * No backend contract is changed; existing TRYST functions and bridges
 * (apiUrl, getAuthHeaders, switchNavSection, openTaskInStudio, ...) are reused.
 */
(function () {
    'use strict';

    var STORE = 'tryst.';
    var DENSITIES = ['standard', 'comfortable', 'compact'];
    var SECTION_LABELS = {
        dashboard: 'Dashboard',
        projects: 'Projects & Repositories',
        queue: 'Tasks & Queue',
        reviews: 'Code Reviews',
        workspaces: 'Workspaces & Sandboxes',
        pools: 'Resource Pools',
        workflows: 'Workflows',
        studio: 'Studio',
        evo: 'EVO Integration',
        admin: 'Administration'
    };

    var state = {
        initialized: false,
        sidebarCollapsed: false,
        inspectorOpen: true,
        inspectorWidth: 320,
        inspectorTab: 'context',
        quickFilter: '',
        projectFilter: '',
        reviewFilter: '',
        runtime: { env: null, health: null, models: null, loaded: false, error: null, at: 0 },
        refreshing: null
    };

    function read(key, fallback) {
        try {
            var v = localStorage.getItem(STORE + key);
            return v !== null ? v : fallback;
        } catch (e) {
            return fallback;
        }
    }

    function write(key, value) {
        try { localStorage.setItem(STORE + key, String(value)); } catch (e) { /* storage unavailable */ }
    }

    function numberRead(key, fallback, min, max) {
        var raw = parseInt(read(key, ''), 10);
        if (isNaN(raw)) return fallback;
        return Math.max(min, Math.min(max, raw));
    }

    function esc(value) {
        if (value === null || value === undefined) return '';
        return String(value)
            .replace(/&/g, '&amp;')
            .replace(/</g, '&lt;')
            .replace(/>/g, '&gt;')
            .replace(/"/g, '&quot;')
            .replace(/'/g, '&#39;');
    }

    function api(path) {
        return (typeof apiUrl === 'function') ? apiUrl(path) : path;
    }

    function headers() {
        if (typeof getAuthHeaders === 'function') {
            try { return getAuthHeaders(); } catch (e) { /* fall through */ }
        }
        return { 'Content-Type': 'application/json' };
    }

    /* ------------------------------------------------------------------ theme + density */
    function currentTheme() {
        return document.documentElement.dataset.theme === 'dark' ? 'dark' : 'light';
    }

    function updateThemeButton() {
        var btn = document.getElementById('trystThemeBtn');
        if (!btn) return;
        var next = currentTheme() === 'dark' ? 'light' : 'dark';
        btn.title = 'Switch to ' + next + ' theme (current: ' + currentTheme() + ')';
        btn.setAttribute('aria-label', btn.title);
    }

    function applyDensity(mode, persist) {
        if (DENSITIES.indexOf(mode) < 0) mode = 'standard';
        document.documentElement.dataset.density = mode;
        if (persist) write('density', mode);
        var btn = document.getElementById('trystDensityBtn');
        if (btn) {
            btn.title = 'UI density: ' + mode + ' — click to change (Ctrl+Shift+D)';
            btn.setAttribute('aria-label', btn.title);
            btn.setAttribute('aria-pressed', mode === 'standard' ? 'false' : 'true');
        }
    }

    function cycleTrystDensity() {
        var current = document.documentElement.dataset.density || 'standard';
        var idx = DENSITIES.indexOf(current);
        var next = DENSITIES[(idx + 1) % DENSITIES.length];
        applyDensity(next, true);
    }

    function initThemeWrapper() {
        updateThemeButton();
        if (typeof window.toggleTrystTheme === 'function' && !window.toggleTrystTheme.__trystWrapped) {
            var original = window.toggleTrystTheme;
            var wrapped = function () {
                original.apply(this, arguments);
                updateThemeButton();
                renderInspector();
            };
            wrapped.__trystWrapped = true;
            window.toggleTrystTheme = wrapped;
        }
    }

    /* ------------------------------------------------------------------ collapsible navigation */
    function applySidebarCollapsed(collapsed, persist) {
        state.sidebarCollapsed = !!collapsed;
        document.body.classList.toggle('tryst-nav-collapsed', state.sidebarCollapsed);
        if (persist) write('layout.sidebarCollapsed', state.sidebarCollapsed ? '1' : '0');
        var btn = document.getElementById('trystSidebarBtn');
        if (btn) {
            btn.classList.toggle('active', !state.sidebarCollapsed);
            btn.setAttribute('aria-pressed', state.sidebarCollapsed ? 'false' : 'true');
            btn.title = state.sidebarCollapsed
                ? 'Show navigation panels (Ctrl+B)'
                : 'Hide navigation panels (Ctrl+B)';
            btn.setAttribute('aria-label', btn.title);
        }
    }

    function toggleTrystSidebar() {
        applySidebarCollapsed(!state.sidebarCollapsed, true);
        window.setTimeout(function () { window.dispatchEvent(new Event('resize')); }, 0);
    }

    /* ------------------------------------------------------------------ splitters */
    var splitters = [];

    function bindSplitter(handle, opts) {
        var target = opts.target;
        if (!handle || !target) return;
        var axis = opts.axis === 'y' ? 'y' : 'x';
        var sign = opts.sign === -1 ? -1 : 1;
        var min = opts.min || 120;
        var max = opts.max || 900;
        var defaultSize = opts.defaultSize || (axis === 'x' ? 280 : 180);

        function apply(size, persist) {
            size = Math.max(min, Math.min(max, Math.round(size)));
            if (axis === 'x') {
                target.style.width = size + 'px';
                target.style.minWidth = min + 'px';
                target.style.flex = 'none';
            } else {
                target.style.height = size + 'px';
                target.style.minHeight = min + 'px';
                target.style.flex = 'none';
            }
            if (persist && opts.storageKey) write(opts.storageKey, size);
            if (typeof opts.onApply === 'function') opts.onApply(size, persist);
            return size;
        }

        if (opts.storageKey) {
            apply(numberRead(opts.storageKey, defaultSize, min, max), false);
        }

        handle.setAttribute('role', 'separator');
        handle.setAttribute('aria-orientation', axis === 'x' ? 'vertical' : 'horizontal');
        handle.setAttribute('tabindex', '0');
        handle.title = opts.title || 'Drag to resize; double-click to reset';

        function startDrag(down) {
            if (down.button !== undefined && down.button !== 0) return;
            down.preventDefault();
            down.stopPropagation();
            handle.classList.add('active');
            document.body.classList.add(axis === 'x' ? 'tryst-dragging-col' : 'tryst-dragging-row');
            var startPos = axis === 'x' ? down.clientX : down.clientY;
            var startSize = axis === 'x' ? target.getBoundingClientRect().width : target.getBoundingClientRect().height;

            function onMove(move) {
                var pos = axis === 'x' ? move.clientX : move.clientY;
                apply(startSize + sign * (pos - startPos), false);
            }
            function onUp() {
                document.removeEventListener('mousemove', onMove);
                document.removeEventListener('mouseup', onUp);
                handle.classList.remove('active');
                document.body.classList.remove('tryst-dragging-col', 'tryst-dragging-row');
                var finalSize = axis === 'x' ? target.getBoundingClientRect().width : target.getBoundingClientRect().height;
                apply(finalSize, true);
            }
            document.addEventListener('mousemove', onMove);
            document.addEventListener('mouseup', onUp);
        }

        handle.addEventListener('mousedown', startDrag);
        handle.addEventListener('dblclick', function () {
            apply(defaultSize, true);
        });
        handle.addEventListener('keydown', function (ev) {
            var step = ev.shiftKey ? 48 : 16;
            var delta = 0;
            if (axis === 'x' && (ev.key === 'ArrowLeft' || ev.key === 'ArrowRight')) {
                delta = (ev.key === 'ArrowRight' ? step : -step) * sign;
            } else if (axis === 'y' && (ev.key === 'ArrowUp' || ev.key === 'ArrowDown')) {
                delta = (ev.key === 'ArrowDown' ? step : -step) * sign;
            } else {
                return;
            }
            ev.preventDefault();
            var current = axis === 'x' ? target.getBoundingClientRect().width : target.getBoundingClientRect().height;
            apply(current + delta, true);
        });
        splitters.push({ handle: handle, target: target, opts: opts });
    }

    function ensureSplitter(handleId, parent, reference, opts, cls) {
        var handle = handleId ? document.getElementById(handleId) : null;
        if (!handle) {
            handle = document.createElement('div');
            handle.className = 'tryst-splitter ' + (cls || 'tryst-splitter-col');
            if (handleId) handle.id = handleId;
            parent.insertBefore(handle, reference);
        }
        handle.className = 'tryst-splitter ' + (cls || 'tryst-splitter-col');
        bindSplitter(handle, opts);
        return handle;
    }

    function initSplitters() {
        // Left navigator panels inside every tab container.
        var sidebarWidth = numberRead('layout.sidebarWidth', 280, 180, 560);
        Array.prototype.forEach.call(document.querySelectorAll('.tryst-workspace .container'), function (container) {
            var sidebar = container.querySelector(':scope > .sidebar');
            var main = container.querySelector(':scope > .main-content');
            if (!sidebar || !main) return;
            sidebar.style.width = sidebarWidth + 'px';
            sidebar.style.flex = 'none';
            var handle = document.createElement('div');
            handle.className = 'tryst-splitter tryst-splitter-col';
            container.insertBefore(handle, main);
            bindSplitter(handle, {
                target: sidebar,
                axis: 'x',
                sign: 1,
                min: 180,
                max: 560,
                defaultSize: 280,
                storageKey: 'layout.sidebarWidth',
                title: 'Drag to resize the navigator; double-click to reset',
                onApply: function (size, persist) {
                    if (!persist) return;
                    Array.prototype.forEach.call(document.querySelectorAll('.tryst-workspace .sidebar'), function (sb) {
                        if (sb.style.display === 'none') return;
                        sb.style.width = size + 'px';
                        sb.style.flex = 'none';
                    });
                }
            });
        });

        // Studio three-column editor + bottom console dock.
        var studioLeft = document.getElementById('studioLeftPanel');
        var studioCenter = document.getElementById('studioCenterPanel');
        var studioRight = document.getElementById('studioRightPanel');
        if (studioLeft && studioCenter && studioRight && studioLeft.parentNode === studioCenter.parentNode) {
            var parent = studioLeft.parentNode;
            ensureSplitter('studioLeftSplitter', parent, studioCenter, {
                target: studioLeft, axis: 'x', sign: 1, min: 180, max: 520,
                defaultSize: 280, storageKey: 'layout.studioLeft',
                title: 'Drag to resize the activity panel; double-click to reset'
            });
            ensureSplitter('studioRightSplitter', parent, studioRight, {
                target: studioRight, axis: 'x', sign: -1, min: 220, max: 560,
                defaultSize: 340, storageKey: 'layout.studioRight',
                title: 'Drag to resize the AI assistant panel; double-click to reset'
            });
        }
        // Studio AI output (feed) / user instruction input sash.
        var studioAiInput = document.getElementById('studioInstructionPanel');
        if (studioRight && studioAiInput && studioAiInput.parentNode === studioRight) {
            ensureSplitter('studioAiInputSplitter', studioRight, studioAiInput, {
                target: studioAiInput, axis: 'y', sign: -1, min: 70, max: 340,
                defaultSize: 96, storageKey: 'layout.studioAiInput',
                title: 'Drag to resize the instruction input; double-click to reset'
            }, 'tryst-splitter-row');
        }
        var studioBottom = document.getElementById('studioBottomPanel');
        if (studioBottom && studioBottom.parentNode) {
            ensureSplitter('studioBottomSplitter', studioBottom.parentNode, studioBottom, {
                target: studioBottom, axis: 'y', sign: -1, min: 100, max: 520,
                defaultSize: 180, storageKey: 'layout.studioBottom',
                title: 'Drag to resize the studio console; double-click to reset'
            }, 'tryst-splitter-row');
        }

        // Workflow designer palette + properties panes.
        var wfTab = document.getElementById('workflowsTab');
        if (wfTab) {
            var palette = wfTab.querySelector('.wf-palette');
            var canvas = wfTab.querySelector('.wf-canvas-area');
            var props = wfTab.querySelector('.wf-props-panel');
            if (palette && canvas) {
                ensureSplitter('wfPaletteSplitter', wfTab, canvas, {
                    target: palette, axis: 'x', sign: 1, min: 180, max: 420,
                    defaultSize: 260, storageKey: 'layout.wfPalette',
                    title: 'Drag to resize the node palette; double-click to reset'
                });
            }
            if (props && canvas) {
                ensureSplitter('wfPropsSplitter', wfTab, props, {
                    target: props, axis: 'x', sign: -1, min: 220, max: 520,
                    defaultSize: 320, storageKey: 'layout.wfProps',
                    title: 'Drag to resize the properties panel; double-click to reset'
                });
            }
        }

        // Context inspector splitter.
        var inspector = document.getElementById('trystInspector');
        if (inspector) {
            var inspectorHandle = document.getElementById('trystInspectorSplitter');
            if (inspectorHandle) {
                bindSplitter(inspectorHandle, {
                    target: inspector,
                    axis: 'x',
                    sign: -1,
                    min: 240,
                    max: 560,
                    defaultSize: 320,
                    storageKey: 'layout.inspectorWidth',
                    title: 'Drag to resize the context inspector; double-click to reset'
                });
            }
        }
    }

    /* ------------------------------------------------------------------ context inspector */
    function applyInspectorWidth(width, persist) {
        width = Math.max(240, Math.min(560, Math.round(width)));
        state.inspectorWidth = width;
        var aside = document.getElementById('trystInspector');
        if (aside) aside.style.width = width + 'px';
        if (persist) write('layout.inspectorWidth', width);
    }

    function applyInspectorOpen(open, persist) {
        state.inspectorOpen = !!open;
        var aside = document.getElementById('trystInspector');
        var splitter = document.getElementById('trystInspectorSplitter');
        if (aside) aside.hidden = !state.inspectorOpen;
        if (splitter) splitter.hidden = !state.inspectorOpen;
        if (persist) write('layout.inspectorOpen', state.inspectorOpen ? '1' : '0');
        var btn = document.getElementById('trystInspectorBtn');
        if (btn) {
            btn.classList.toggle('active', state.inspectorOpen);
            btn.setAttribute('aria-pressed', state.inspectorOpen ? 'true' : 'false');
            btn.title = state.inspectorOpen
                ? 'Hide context inspector (Ctrl+Shift+B)'
                : 'Show context inspector (Ctrl+Shift+B)';
        }
        if (state.inspectorOpen) refreshInspector();
    }

    function toggleTrystInspector() {
        applyInspectorOpen(!state.inspectorOpen, true);
    }

    function setInspectorTab(tab) {
        if (['context', 'runtime', 'diagnostics'].indexOf(tab) < 0) tab = 'context';
        state.inspectorTab = tab;
        write('layout.inspectorTab', tab);
        ['context', 'runtime', 'diagnostics'].forEach(function (name) {
            var pane = document.getElementById('trystInspector' + name.charAt(0).toUpperCase() + name.slice(1));
            var btn = document.getElementById('trystInspectorTab' + name.charAt(0).toUpperCase() + name.slice(1));
            if (pane) pane.hidden = (name !== tab);
            if (btn) {
                btn.classList.toggle('active', name === tab);
                btn.setAttribute('aria-selected', name === tab ? 'true' : 'false');
            }
        });
        renderInspector();
    }

    function selectedLabel(selectId) {
        var sel = document.getElementById(selectId);
        if (!sel || !sel.options || sel.selectedIndex < 0) return '';
        return sel.options[sel.selectedIndex].textContent || '';
    }

    function statusBadge(status) {
        var s = String(status || '').toUpperCase();
        var cls = 'info';
        if (/FAIL|ERROR|REJECT|CANCEL|UNAVAIL|BLOCKED|OFFLINE|LOST/.test(s)) cls = 'error';
        else if (/DEGRAD|WARN|WAIT|PAUSE|QUEUED|PENDING|RECOVERY|UNKNOWN/.test(s)) cls = 'warning';
        else if (/COMPLET|SUCCESS|OPERATIONAL|READY|CONNECTED|APPROVED|ONLINE|ACTIVE|AVAILABLE/.test(s)) cls = 'success';
        return '<span class="badge ' + cls + '">' + esc(status || 'unknown') + '</span>';
    }

    function renderInspectorContext() {
        var container = document.getElementById('trystInspectorContext');
        if (!container) return;
        var ui = window.trystUiState || {};
        var section = ui.section || 'reviews';
        var project = ui.project || null;
        var review = ui.review || null;
        var task = ui.task || null;
        var env = state.runtime.env;
        var html = '';

        html += '<div class="card"><div class="inspector-section-title">Active Workbench Area</div>' +
            '<div><b>' + esc(SECTION_LABELS[section] || section) + '</b></div>' +
            '<div class="inspector-kv" style="margin-top:6px;"><dt>View</dt><dd>' + esc(section) + '</dd>' +
            '<dt>Project filter</dt><dd>' + esc(selectedLabel('globalProjectSelector') || 'All projects') + '</dd></div></div>';

        if (project) {
            html += '<div class="card"><div class="inspector-section-title">Selected Project</div>' +
                '<div><b>' + esc(project.name || project.id || '') + '</b></div>' +
                '<dl class="inspector-kv" style="margin-top:6px;">' +
                '<dt>ID</dt><dd>' + esc((project.id || '').substring(0, 8)) + '</dd>' +
                '<dt>Repository</dt><dd>' + esc(project.repositoryUrl || 'not configured') + '</dd>' +
                '<dt>Branch</dt><dd>' + esc(project.defaultBranch || 'main') + '</dd>' +
                '<dt>Status</dt><dd>' + esc(project.status || 'UNKNOWN') + '</dd></dl></div>';
        }
        if (review) {
            html += '<div class="card"><div class="inspector-section-title">Selected Review</div>' +
                '<div><b>' + esc(review.branch || review.id || '') + '</b> ' + statusBadge(review.status) + '</div>' +
                '<dl class="inspector-kv" style="margin-top:6px;">' +
                '<dt>Review</dt><dd>' + esc((review.id || '').substring(0, 8)) + '</dd>' +
                '<dt>Task</dt><dd>' + esc(review.taskId ? review.taskId.substring(0, 8) : '—') + '</dd>' +
                '<dt>Revisions</dt><dd>' + esc(review.revisionCount || 1) + '</dd></dl></div>';
        }
        if (task) {
            html += '<div class="card"><div class="inspector-section-title">Active Studio Task</div>' +
                '<div><b>' + esc(task.title || 'Studio Task') + '</b> ' + statusBadge(task.status) + '</div>' +
                '<dl class="inspector-kv" style="margin-top:6px;">' +
                '<dt>Task</dt><dd>' + esc((task.taskId || '').substring(0, 8)) + '</dd>' +
                '<dt>Branch</dt><dd>' + esc(task.currentBranch || 'master') + '</dd>' +
                '<dt>Modified files</dt><dd>' + esc((task.modifiedFiles || []).length) + '</dd>' +
                '<dt>Events</dt><dd>' + esc((task.events || []).length) + '</dd></dl></div>';
        }
        if (!project && !review && !task) {
            html += '<div class="card"><div class="inspector-section-title">Selection</div>' +
                '<div class="muted" style="font-size:var(--fs-sm);">Select a project, task, workspace or code review to inspect its context here.</div></div>';
        }

        if (env) {
            html += '<div class="card"><div class="inspector-section-title">Execution Environment</div>' +
                '<div style="display:flex; align-items:center; gap:6px; flex-wrap:wrap;">' +
                (env.ready ? '<span class="badge success">READY</span>' : '<span class="badge error">NOT READY</span>') +
                '<span class="muted" style="font-size:var(--fs-xs);">' + esc(env.message || '') + '</span></div></div>';
        }
        html += '<div class="inspector-actions">' +
            '<button class="btn small" type="button" onclick="openNewTaskModal()" title="Create a new coding task">New Task</button>' +
            '<button class="btn small" type="button" onclick="switchNavSection(\'queue\')" title="Open the task queue">Task Queue</button>' +
            '<button class="btn small" type="button" onclick="switchNavSection(\'reviews\')" title="Open code reviews">Code Reviews</button>' +
            '<button class="btn small" type="button" onclick="switchNavSection(\'studio\')" title="Open Studio">Studio</button>' +
            '</div>';
        container.innerHTML = html;
    }

    function renderInspectorRuntime() {
        var container = document.getElementById('trystInspectorRuntime');
        if (!container) return;
        var env = state.runtime.env;
        var health = state.runtime.health;
        var models = state.runtime.models;
        var html = '';

        if (!state.runtime.loaded && !state.runtime.error) {
            container.innerHTML = '<div class="muted">Loading runtime information…</div>';
            return;
        }
        if (state.runtime.error && !env && !health) {
            container.innerHTML = '<div class="card"><div class="badge error">UNAVAILABLE</div><div class="muted" style="margin-top:6px;">' + esc(state.runtime.error) + '</div></div>';
            return;
        }

        if (env) {
            var ai = env.aiEnvironment || {};
            html += '<div class="card"><div class="inspector-section-title">Execution Readiness</div>' +
                '<div style="display:flex; gap:6px; align-items:center; flex-wrap:wrap;">' +
                (env.ready ? '<span class="badge success">READY</span>' : '<span class="badge error">NOT READY</span>') +
                '<span class="muted" style="font-size:var(--fs-xs);">' + esc(env.checkedAt || env.timestamp || '') + '</span></div>' +
                (env.message ? '<div class="muted" style="margin-top:6px; font-size:var(--fs-xs);">' + esc(env.message) + '</div>' : '') +
                '</div>';
            html += '<div class="card"><div class="inspector-section-title">Provider &amp; Model</div><dl class="inspector-kv">' +
                '<dt>Provider</dt><dd>' + esc(ai.providerId || '—') + (ai.providerType ? ' (' + esc(ai.providerType) + ')' : '') + '</dd>' +
                '<dt>Endpoint</dt><dd>' + esc(ai.endpoint || '—') + '</dd>' +
                '<dt>Provider state</dt><dd>' + (ai.providerEnabled === false ? 'disabled' : 'enabled') +
                (ai.providerReachable === true ? ', reachable' : ai.providerReachable === false ? ', unreachable' : '') + '</dd>' +
                '<dt>Selected model</dt><dd>' + esc(ai.modelId || '—') + '</dd>' +
                '<dt>Model loaded</dt><dd>' + (ai.modelLoaded === true ? 'yes' : ai.modelLoaded === false ? 'no' : '—') + '</dd>' +
                '<dt>Model readiness</dt><dd>' + esc(ai.readiness || '—') + '</dd></dl></div>';
        }
        if (models && models.models) {
            var list = models.models;
            var available = list.filter(function (m) { return m.available !== false; }).length;
            html += '<div class="card"><div class="inspector-section-title">Model Catalog</div><dl class="inspector-kv">' +
                '<dt>Published models</dt><dd>' + esc(list.length) + '</dd>' +
                '<dt>Available</dt><dd>' + esc(available) + '</dd></dl>' +
                (list.length ? '<div style="margin-top:8px; display:flex; flex-direction:column; gap:4px;">' +
                    list.slice(0, 8).map(function (m) {
                        return '<div style="display:flex; justify-content:space-between; gap:6px; font-size:var(--fs-xs);"><span class="mono" style="word-break:break-word;">' +
                            esc(m.id || m.model || '') + '</span><span class="badge ' + (m.available === false ? 'muted' : 'success') + '">' +
                            esc(m.providerId || '') + '</span></div>';
                    }).join('') + (list.length > 8 ? '<div class="muted" style="font-size:var(--fs-xs);">+' + (list.length - 8) + ' more</div>' : '') +
                    '</div>' : '') + '</div>';
        }
        if (health) {
            html += '<div class="card"><div class="inspector-section-title">Server Health</div><dl class="inspector-kv">' +
                '<dt>Health</dt><dd>' + esc(health.health || '?') + '</dd>' +
                '<dt>Version</dt><dd>' + esc(health.version || '?') + '</dd>' +
                '<dt>Uptime</dt><dd>' + esc(Math.floor((health.uptimeSeconds || 0) / 60)) + ' min</dd>' +
                '<dt>Provider model</dt><dd>' + esc((health.components && health.components.aiProvider && health.components.aiProvider.modelConfigured) || '—') + '</dd>' +
                '<dt>Queue</dt><dd>' + esc((health.queue && health.queue.queuedTasks) || 0) + ' queued / ' +
                esc((health.queue && health.queue.activeTasks) || 0) + ' active</dd></dl></div>';
        }
        container.innerHTML = html || '<div class="muted">No runtime data available.</div>';
    }

    function renderInspectorDiagnostics() {
        var container = document.getElementById('trystInspectorDiagnostics');
        if (!container) return;
        var env = state.runtime.env;
        var health = state.runtime.health;
        if (!env && !state.runtime.error) {
            container.innerHTML = '<div class="muted">Loading diagnostics…</div>';
            return;
        }
        var html = '';
        if (state.runtime.error) {
            html += '<div class="card"><div class="inspector-section-title">Last Error</div><div class="danger-text" style="font-size:var(--fs-xs);">' + esc(state.runtime.error) + '</div></div>';
        }
        if (env) {
            html += '<div class="card"><div class="inspector-section-title">Execution Environment Checks</div><dl class="inspector-kv">' +
                '<dt>Last check</dt><dd>' + esc(env.lastSuccessfulCheck || env.timestamp || '—') + '</dd>' +
                '<dt>Last failure</dt><dd>' + esc(env.lastFailedCheck || '—') + '</dd>' +
                '<dt>Required</dt><dd>' + esc((env.requiredComponents || []).join(', ') || '—') + '</dd></dl>' +
                (env.problems && env.problems.length
                    ? '<div style="margin-top:8px;"><div class="inspector-section-title">Problems</div><ul style="margin:0; padding-left:16px; color:var(--err); font-size:var(--fs-xs);">' +
                      env.problems.map(function (p) { return '<li>' + esc(p) + '</li>'; }).join('') + '</ul></div>'
                    : '<div class="muted" style="margin-top:8px; font-size:var(--fs-xs);">No execution-environment problems reported.</div>') +
                '</div>';
            var components = env.components || [];
            if (components.length) {
                html += '<div class="card"><div class="inspector-section-title">Components</div>' +
                    components.map(function (c) {
                        return '<div style="padding:4px 0; border-bottom:1px solid var(--border); font-size:var(--fs-xs);">' +
                            '<div style="display:flex; justify-content:space-between; gap:6px; align-items:center;"><b>' + esc(c.name || c.id) + '</b>' + statusBadge(c.health) + '</div>' +
                            '<div class="muted" style="word-break:break-word;">' + esc(c.detail || '') + '</div></div>';
                    }).join('') + '</div>';
            }
        }
        if (health) {
            var comps = health.components || {};
            html += '<div class="card"><div class="inspector-section-title">Service Health</div>' +
                Object.keys(comps).map(function (name) {
                    var c = comps[name] || {};
                    return '<div style="display:flex; justify-content:space-between; gap:6px; padding:3px 0; font-size:var(--fs-xs);">' +
                        '<span>' + esc(name) + '</span>' + statusBadge(c.status) + '</div>';
                }).join('') + '</div>';
        }
        html += '<div class="inspector-actions">' +
            '<button class="btn small" type="button" onclick="window.trystWorkbench.refreshEnvironmentStatus()" title="Re-run execution environment checks">Re-check environment</button>' +
            '<button class="btn small" type="button" onclick="switchNavSection(\'admin\')" title="Open administration diagnostics">Open diagnostics</button>' +
            '</div>';
        container.innerHTML = html;
    }

    function renderInspector() {
        renderInspectorContext();
        renderInspectorRuntime();
        renderInspectorDiagnostics();
    }

    function fetchJson(path) {
        return fetch(api(path), { headers: headers() })
            .then(function (res) {
                if (!res.ok) throw new Error('HTTP ' + res.status + ' for ' + path);
                return res.json();
            });
    }

    function refreshInspector(force) {
        if (state.refreshing) return state.refreshing;
        if (!force && Date.now() - state.runtime.at < 4000) {
            renderInspector();
            return Promise.resolve(state.runtime);
        }
        if (!state.inspectorOpen && !force) {
            renderInspector();
            return Promise.resolve(state.runtime);
        }
        state.refreshing = Promise.allSettled([
            fetchJson('/api/environment'),
            fetchJson('/api/health'),
            fetchJson('/api/models')
        ]).then(function (results) {
            var errors = [];
            if (results[0].status === 'fulfilled') state.runtime.env = results[0].value;
            else errors.push('environment: ' + results[0].reason);
            if (results[1].status === 'fulfilled') state.runtime.health = results[1].value;
            else errors.push('health: ' + results[1].reason);
            if (results[2].status === 'fulfilled') state.runtime.models = results[2].value;
            else state.runtime.models = null;
            state.runtime.loaded = true;
            state.runtime.error = errors.length ? errors.join('; ') : null;
            state.runtime.at = Date.now();
            state.refreshing = null;
            renderInspector();
            updateEnvironmentStatus();
            renderDashboardRuntimeModels();
            return state.runtime;
        }).catch(function (err) {
            state.runtime.error = String(err);
            state.runtime.loaded = true;
            state.runtime.at = Date.now();
            state.refreshing = null;
            renderInspector();
            return state.runtime;
        });
        return state.refreshing;
    }

    function updateEnvironmentStatus() {
        var env = state.runtime.env;
        var pill = document.getElementById('trystEnvStatus');
        var badge = document.getElementById('trystEnvBadge');
        if (!pill) return;
        if (!env) {
            pill.className = 'status-pill';
            pill.innerHTML = '<span class="dot"></span>' + (state.runtime.error ? 'environment unavailable' : 'checking...');
            pill.title = state.runtime.error || 'Execution environment readiness';
            return;
        }
        pill.className = 'status-pill ' + (env.ready ? 'ok' : 'err');
        pill.innerHTML = '<span class="dot"></span>' + (env.ready ? 'environment ready' : 'environment blocked');
        pill.title = env.message || 'Execution environment readiness';
        if (badge) {
            badge.textContent = env.ready ? 'READY' : 'BLOCKED';
            badge.title = env.message || badge.title;
        }
    }

    function refreshEnvironmentStatus() {
        return fetch(api('/api/environment/refresh'), { method: 'POST', headers: headers() })
            .catch(function () { /* refresh failure is reported by the follow-up read */ })
            .then(function () {
                if (typeof loadDashboardEnvironment === 'function') { try { loadDashboardEnvironment(); } catch (e) { /* optional */ } }
                if (typeof loadDashboardStats === 'function') { try { loadDashboardStats(); } catch (e) { /* optional */ } }
                return refreshInspector(true);
            });
    }

    function renderDashboardRuntimeModels() {
        var container = document.getElementById('dashRuntimeModels');
        if (!container) return;
        var env = state.runtime.env;
        var health = state.runtime.health;
        var models = state.runtime.models;
        if (!state.runtime.loaded) {
            container.textContent = 'Loading runtime and model information...';
            return;
        }
        if (!env && !health && state.runtime.error) {
            container.innerHTML = '<span class="danger-text">Runtime information unavailable: ' + esc(state.runtime.error) + '</span>';
            return;
        }
        var ai = (env && env.aiEnvironment) || {};
        var list = (models && models.models) || [];
        var available = list.filter(function (m) { return m.available !== false; }).length;
        var html = '<div style="display:flex; gap:8px; flex-wrap:wrap; align-items:center; margin-bottom:8px;">' +
            (env && env.ready ? '<span class="badge success">ENVIRONMENT READY</span>' : '<span class="badge error">ENVIRONMENT BLOCKED</span>') +
            '<span class="badge ' + (ai.modelLoaded ? 'success' : 'warning') + '">' +
            (ai.modelLoaded ? 'MODEL LOADED' : 'MODEL NOT LOADED') + '</span>' +
            '<button class="btn small" type="button" onclick="window.trystWorkbench.refreshInspector(true)" title="Refresh runtime and model information">Refresh</button></div>' +
            '<dl class="kv">' +
            '<dt>Provider</dt><dd>' + esc(ai.providerId || '—') + (ai.providerType ? ' (' + esc(ai.providerType) + ')' : '') + ' @ ' + esc(ai.endpoint || '—') + '</dd>' +
            '<dt>Selected model</dt><dd>' + esc(ai.modelId || '—') + ' — readiness ' + esc(ai.readiness || '—') + '</dd>' +
            '<dt>Catalog</dt><dd>' + list.length + ' published models (' + available + ' available)</dd>' +
            '<dt>TRYST health</dt><dd>' + esc((health && health.health) || '?') + ' · v' + esc((health && health.version) || '?') +
            ' · up ' + Math.floor(((health && health.uptimeSeconds) || 0) / 60) + 'm</dd>' +
            '</dl>';
        container.innerHTML = html;
    }

    function loadDashboardRuntimeModels() {
        return refreshInspector(true);
    }

    /* ------------------------------------------------------------------ quick filter + list filters */
    function visibleSectionId() {
        var ui = window.trystUiState || {};
        if (ui.section) return ui.section;
        return 'reviews';
    }

    function applyQuickFilter(query) {
        var q = String(query || '').trim().toLowerCase();
        state.quickFilter = q;
        var input = document.getElementById('trystQuickFilter');
        if (input && input.value !== String(query || '')) input.value = String(query || '');
        var sectionId = visibleSectionId();
        var tab = document.getElementById(sectionId + 'Tab') || document.getElementById('trystWorkspace');
        if (!tab) return;
        Array.prototype.forEach.call(tab.querySelectorAll('table tr'), function (row) {
            if (row.querySelector('th') || row.classList.contains('tryst-empty-row')) {
                row.classList.remove('tryst-filter-hidden');
                return;
            }
            var match = !q || (row.textContent || '').toLowerCase().indexOf(q) >= 0;
            row.classList.toggle('tryst-filter-hidden', !match);
        });
        Array.prototype.forEach.call(tab.querySelectorAll('.list-item, .proj-node'), function (el) {
            if (el.classList.contains('proj-node')) {
                var match = !q || (el.textContent || '').toLowerCase().indexOf(q) >= 0;
                el.classList.toggle('tryst-filter-hidden', !match);
            } else {
                var matchItem = !q || (el.textContent || '').toLowerCase().indexOf(q) >= 0;
                el.classList.toggle('tryst-filter-hidden', !matchItem);
            }
        });
        Array.prototype.forEach.call(tab.querySelectorAll('table[data-tryst-enhanced="1"]'), function (table) {
            if (typeof table.__trystUpdateSummary === 'function') table.__trystUpdateSummary();
        });
    }

    function clearQuickFilter() {
        state.quickFilter = '';
        var input = document.getElementById('trystQuickFilter');
        if (input) input.value = '';
        applyQuickFilter('');
    }

    function filterProjects(value) {
        state.projectFilter = String(value || '').trim().toLowerCase();
        Array.prototype.forEach.call(document.querySelectorAll('#projectsSideList .proj-node'), function (node) {
            var match = !state.projectFilter || (node.textContent || '').toLowerCase().indexOf(state.projectFilter) >= 0;
            node.classList.toggle('tryst-filter-hidden', !match);
        });
    }

    function filterReviews(value) {
        state.reviewFilter = String(value || '').trim().toLowerCase();
        Array.prototype.forEach.call(document.querySelectorAll('#reviewList .list-item'), function (node) {
            var match = !state.reviewFilter || (node.textContent || '').toLowerCase().indexOf(state.reviewFilter) >= 0;
            node.classList.toggle('tryst-filter-hidden', !match);
        });
    }

    /* ------------------------------------------------------------------ configurable tables */
    var tableObserver = null;

    function storageKeyForTable(table, container, index) {
        var containerId = container && container.id ? container.id : 'view';
        return 'table.' + containerId + '.' + index;
    }

    function readTableState(key) {
        try {
            var raw = localStorage.getItem(STORE + key);
            return raw ? JSON.parse(raw) : {};
        } catch (e) {
            return {};
        }
    }

    function writeTableState(key, data) {
        try { localStorage.setItem(STORE + key, JSON.stringify(data)); } catch (e) { /* ignore */ }
    }

    function computeContainer(table) {
        var node = table.parentNode;
        while (node && node !== document.body) {
            if (node.id && node.id !== 'trystWorkspace') return node;
            node = node.parentNode;
        }
        return node;
    }

    function enhanceTable(table) {
        if (table.dataset.trystEnhanced === '1') return;
        table.dataset.trystEnhanced = '1';
        if (table.closest('.tryst-help, .tryst-no-enhance')) return;

        // Locate/compose the header row and body rows without breaking existing markup.
        var headerRow = table.tHead ? table.tHead.rows[0] : null;
        if (!headerRow) {
            var allRows = Array.prototype.slice.call(table.querySelectorAll('tr'));
            headerRow = allRows.find(function (r) { return r.querySelector('th'); });
        }
        if (!headerRow) { table.classList.add('data-table'); return; }
        if (!table.tHead) {
            var thead = document.createElement('thead');
            table.insertBefore(thead, table.firstChild);
            thead.appendChild(headerRow);
        }
        var tbody = table.tBodies && table.tBodies.length ? table.tBodies[0] : null;
        if (!tbody) {
            tbody = document.createElement('tbody');
            table.appendChild(tbody);
        }
        // Move data rows (non-header) into the tbody; preserves onclick attributes/classes.
        Array.prototype.forEach.call(table.querySelectorAll('tr'), function (r) {
            if (r === headerRow || r.closest('thead')) return;
            if (r.querySelector('th')) return;
            if (r.parentNode !== tbody) tbody.appendChild(r);
        });

        var headers = Array.prototype.slice.call(headerRow.querySelectorAll('th'));
        if (!headers.length) return;
        var columnCount = headers.length;
        table.classList.add('data-table');

        var container = computeContainer(table);
        var containerTables = container ? Array.prototype.slice.call(container.querySelectorAll('table')) : [];
        var index = Math.max(0, containerTables.indexOf(table));
        var key = storageKeyForTable(table, container, index);
        table.dataset.trystKey = key;
        var saved = readTableState(key);
        var hiddenColumns = Array.isArray(saved.hidden) ? saved.hidden.slice() : [];
        var columnWidths = saved.widths || {};

        // Wrap table in a horizontally-shifting scroll container if not already inside one.
        var scrollHost = table.parentNode;
        if (!scrollHost.classList.contains('tryst-table-scroll')) {
            var wrapper = document.createElement('div');
            wrapper.className = 'tryst-table-scroll';
            table.parentNode.insertBefore(wrapper, table);
            wrapper.appendChild(table);
            scrollHost = wrapper;
            var toolbar = document.createElement('div');
            toolbar.className = 'table-toolbar tryst-table-toolbar';
            var searchInput = document.createElement('input');
            searchInput.type = 'search';
            searchInput.placeholder = 'Filter table rows...';
            searchInput.title = 'Filter the rows of this table';
            searchInput.setAttribute('aria-label', 'Filter table rows');
            var summary = document.createElement('span');
            summary.className = 'summary';
            var colWrap = document.createElement('div');
            colWrap.className = 'tryst-table-toolbar-wrap';
            var colBtn = document.createElement('button');
            colBtn.type = 'button';
            colBtn.className = 'btn small';
            colBtn.textContent = 'Columns';
            colBtn.title = 'Show or hide table columns';
            var colMenu = document.createElement('div');
            colMenu.className = 'tryst-col-menu';
            colMenu.hidden = true;
            colWrap.appendChild(colBtn);
            colWrap.appendChild(colMenu);
            toolbar.appendChild(searchInput);
            toolbar.appendChild(summary);
            toolbar.appendChild(colWrap);
            scrollHost.parentNode.insertBefore(toolbar, scrollHost);

            colBtn.addEventListener('click', function (ev) {
                ev.stopPropagation();
                colMenu.hidden = !colMenu.hidden;
            });
            document.addEventListener('click', function (ev) {
                if (!colMenu.hidden && !colWrap.contains(ev.target)) colMenu.hidden = true;
            });

            headers.forEach(function (th, colIndex) {
                var label = document.createElement('label');
                var cb = document.createElement('input');
                cb.type = 'checkbox';
                cb.checked = hiddenColumns.indexOf(colIndex) < 0;
                cb.addEventListener('change', function () {
                    var pos = hiddenColumns.indexOf(colIndex);
                    if (cb.checked && pos >= 0) hiddenColumns.splice(pos, 1);
                    else if (!cb.checked && pos < 0) hiddenColumns.push(colIndex);
                    applyColumnVisibility();
                    persistTableState();
                });
                var text = document.createElement('span');
                text.textContent = (th.textContent || ('Column ' + (colIndex + 1))).replace(/\s+/g, ' ').trim();
                label.appendChild(cb);
                label.appendChild(text);
                colMenu.appendChild(label);
            });
        } else {
            // already wrapped on a re-render path
            var existingToolbar = scrollHost.previousElementSibling;
            if (existingToolbar && existingToolbar.classList.contains('tryst-table-toolbar')) {
                var si = existingToolbar.querySelector('input[type="search"]');
                var sm = existingToolbar.querySelector('.summary');
                if (si) searchInput = si;
                if (sm) summary = sm;
            }
        }

        function applyColumnVisibility() {
            headers.forEach(function (th, colIndex) {
                th.classList.toggle('value-hidden', hiddenColumns.indexOf(colIndex) >= 0);
            });
            Array.prototype.forEach.call(tbody.rows, function (row) {
                if (row.classList.contains('tryst-empty-row')) return;
                Array.prototype.forEach.call(row.cells, function (cell, cellIndex) {
                    if (cellIndex < columnCount) {
                        cell.classList.toggle('value-hidden', hiddenColumns.indexOf(cellIndex) >= 0);
                    }
                });
            });
            if (colMenu) {
                Array.prototype.forEach.call(colMenu.querySelectorAll('input[type="checkbox"]'), function (cb, i) {
                    cb.checked = hiddenColumns.indexOf(i) < 0;
                });
            }
        }

        function persistTableState() {
            writeTableState(key, { hidden: hiddenColumns, widths: columnWidths });
        }

        // Restore/resize columns.
        headers.forEach(function (th, colIndex) {
            if (columnWidths[colIndex]) {
                th.style.width = columnWidths[colIndex] + 'px';
                table.style.tableLayout = 'fixed';
            }
            var resizer = document.createElement('span');
            resizer.className = 'col-resizer';
            resizer.setAttribute('tabindex', '0');
            resizer.setAttribute('role', 'separator');
            resizer.setAttribute('aria-orientation', 'vertical');
            resizer.title = 'Drag to resize column; double-click to reset';
            resizer.addEventListener('click', function (ev) { ev.stopPropagation(); });
            resizer.addEventListener('mousedown', function (ev) {
                if (ev.button !== 0) return;
                ev.preventDefault();
                ev.stopPropagation();
                var startX = ev.clientX;
                var startWidth = th.getBoundingClientRect().width;
                resizer.classList.add('active');
                document.body.classList.add('col-resizing');
                function onMove(move) {
                    var width = Math.max(48, Math.round(startWidth + (move.clientX - startX)));
                    th.style.width = width + 'px';
                    table.style.tableLayout = 'fixed';
                    columnWidths[colIndex] = width;
                }
                function onUp() {
                    document.removeEventListener('mousemove', onMove);
                    document.removeEventListener('mouseup', onUp);
                    resizer.classList.remove('active');
                    document.body.classList.remove('col-resizing');
                    persistTableState();
                    applyColumnVisibility();
                }
                document.addEventListener('mousemove', onMove);
                document.addEventListener('mouseup', onUp);
            });
            resizer.addEventListener('dblclick', function (ev) {
                ev.stopPropagation();
                th.style.width = '';
                delete columnWidths[colIndex];
                persistTableState();
            });
            resizer.addEventListener('keydown', function (ev) {
                if (ev.key !== 'ArrowLeft' && ev.key !== 'ArrowRight') return;
                ev.stopPropagation();
                ev.preventDefault();
                var current = th.getBoundingClientRect().width;
                var width = Math.max(48, Math.round(current + (ev.key === 'ArrowRight' ? 16 : -16)));
                th.style.width = width + 'px';
                table.style.tableLayout = 'fixed';
                columnWidths[colIndex] = width;
                persistTableState();
            });
            th.appendChild(resizer);
        });

        // Sorting.
        var sortState = { index: -1, dir: 1 };
        function sortMark(th) {
            Array.prototype.forEach.call(headers, function (h) {
                var mark = h.querySelector('.sort-mark');
                if (mark) mark.remove();
                h.removeAttribute('aria-sort');
            });
            if (sortState.index >= 0 && headers[sortState.index] === th) {
                var mark = document.createElement('span');
                mark.className = 'sort-mark';
                mark.textContent = sortState.dir > 0 ? '▲' : '▼';
                th.appendChild(mark);
                th.setAttribute('aria-sort', sortState.dir > 0 ? 'ascending' : 'descending');
            }
        }
        function sortBy(colIndex) {
            if (sortState.index === colIndex) sortState.dir = -sortState.dir;
            else { sortState.index = colIndex; sortState.dir = 1; }
            var rows = Array.prototype.slice.call(tbody.rows).filter(function (r) {
                return !r.classList.contains('tryst-empty-row');
            });
            rows.sort(function (a, b) {
                var av = (a.cells[colIndex] ? a.cells[colIndex].textContent : '').trim();
                var bv = (b.cells[colIndex] ? b.cells[colIndex].textContent : '').trim();
                var an = parseFloat(av.replace(/[^0-9eE+.,-]/g, ''));
                var bn = parseFloat(bv.replace(/[^0-9eE+.,-]/g, ''));
                if (!isNaN(an) && !isNaN(bn)) return (an - bn) * sortState.dir;
                return av.localeCompare(bv) * sortState.dir;
            });
            rows.forEach(function (row) { tbody.appendChild(row); });
            sortMark(headers[colIndex]);
        }
        headers.forEach(function (th, colIndex) {
            th.classList.add('sortable');
            th.setAttribute('tabindex', '0');
            th.title = 'Click to sort by ' + ((th.textContent || '').trim() || ('column ' + (colIndex + 1)));
            th.addEventListener('click', function (ev) {
                if (ev.target && ev.target.classList && ev.target.classList.contains('col-resizer')) return;
                sortBy(colIndex);
            });
            th.addEventListener('keydown', function (ev) {
                if (ev.key === 'Enter' || ev.key === ' ') {
                    ev.preventDefault();
                    sortBy(colIndex);
                }
            });
        });

        // Row filtering + summary.
        function updateSummary() {
            var rows = Array.prototype.slice.call(tbody.rows).filter(function (r) {
                return !r.classList.contains('tryst-empty-row');
            });
            var total = rows.length;
            var visible = rows.filter(function (r) {
                return !r.classList.contains('tryst-search-hidden') && !r.classList.contains('tryst-filter-hidden');
            }).length;
            if (summary) summary.textContent = visible === total ? (total + ' rows') : (visible + ' of ' + total + ' rows');
            var emptyRow = tbody.querySelector('.tryst-empty-row');
            if (emptyRow) emptyRow.hidden = visible > 0;
        }
        var emptyRow = tbody.querySelector('.tryst-empty-row');
        if (!emptyRow) {
            emptyRow = document.createElement('tr');
            emptyRow.className = 'tryst-empty-row';
            var emptyCell = document.createElement('td');
            emptyCell.colSpan = columnCount;
            emptyCell.className = 'empty-filtered';
            emptyCell.textContent = 'No matching rows.';
            emptyRow.appendChild(emptyCell);
            emptyRow.hidden = true;
            tbody.appendChild(emptyRow);
        }
        if (searchInput) {
            searchInput.addEventListener('input', function () {
                var q = searchInput.value.trim().toLowerCase();
                Array.prototype.forEach.call(tbody.rows, function (row) {
                    if (row.classList.contains('tryst-empty-row')) return;
                    var match = !q || (row.textContent || '').toLowerCase().indexOf(q) >= 0;
                    row.classList.toggle('tryst-search-hidden', !match);
                });
                updateSummary();
            });
        }
        applyColumnVisibility();
        updateSummary();
        table.__trystUpdateSummary = updateSummary;
    }

    function enhanceTables() {
        var root = document.getElementById('trystWorkspace');
        if (!root) return;
        Array.prototype.forEach.call(root.querySelectorAll('table'), function (table) {
            enhanceTable(table);
        });
    }

    function scheduleEnhance() {
        if (tableObserver) tableObserver.disconnect();
        enhanceTables();
        if (state.quickFilter) applyQuickFilter(state.quickFilter);
        observeWorkspace();
    }

    function observeWorkspace() {
        var root = document.getElementById('trystWorkspace');
        if (!root || typeof MutationObserver === 'undefined') return;
        if (!tableObserver) {
            tableObserver = new MutationObserver(function () {
                window.clearTimeout(observeWorkspace._timer);
                observeWorkspace._timer = window.setTimeout(scheduleEnhance, 60);
            });
        }
        tableObserver.observe(root, { childList: true, subtree: true });
    }

    /* ------------------------------------------------------------------ initialisation + shortcut wiring */
    function isTypingTarget(target) {
        if (!target) return false;
        var tag = (target.tagName || '').toLowerCase();
        return tag === 'input' || tag === 'textarea' || tag === 'select' || target.isContentEditable;
    }

    function init() {
        if (state.initialized) return;
        state.initialized = true;

        // Theme / density
        initThemeWrapper();
        applyDensity(document.documentElement.dataset.density || read('density', 'standard'), false);

        // Collapsible navigator + inspector state
        applySidebarCollapsed(read('layout.sidebarCollapsed', '0') === '1', false);
        state.inspectorTab = read('layout.inspectorTab', 'context');
        if (['context', 'runtime', 'diagnostics'].indexOf(state.inspectorTab) < 0) state.inspectorTab = 'context';
        setInspectorTab(state.inspectorTab);
        applyInspectorOpen(read('layout.inspectorOpen', '1') !== '0', false);

        // Splitters (navigator, studio, workflows, inspector)
        initSplitters();
        applyInspectorWidth(numberRead('layout.inspectorWidth', 320, 240, 560), false);

        // Tables + quick filter
        observeWorkspace();
        enhanceTables();

        // Live context events raised by the TRYST SPA.
        window.addEventListener('tryst:section-changed', function () {
            applyQuickFilter(state.quickFilter);
            refreshInspector(false);
        });
        window.addEventListener('tryst:context-changed', function () {
            renderInspectorContext();
            refreshInspector(false);
        });
        ['click', 'change'].forEach(function (evt) {
            document.addEventListener(evt, function (ev) {
                var target = ev.target;
                if (target && target.id === 'globalProjectSelector') {
                    renderInspectorContext();
                }
            }, true);
        });

        // Refresh environment status immediately and periodically (low frequency).
        refreshInspector(true);
        window.setInterval(function () {
            if (!document.hidden) refreshInspector(false);
        }, 30000);

        // Keyboard shortcuts matching the EVO workbench interaction model.
        document.addEventListener('keydown', function (ev) {
            var mod = ev.ctrlKey || ev.metaKey;
            if (!mod) return;
            var key = (ev.key || '').toLowerCase();
            if (key === 'b' && ev.shiftKey) {
                ev.preventDefault();
                toggleTrystInspector();
            } else if (key === 'b') {
                if (isTypingTarget(ev.target)) return;
                ev.preventDefault();
                toggleTrystSidebar();
            } else if (key === 'd' && ev.shiftKey) {
                ev.preventDefault();
                cycleTrystDensity();
            }
        });
    }

    // Public surface used by inline handlers and the TRYST SPA.
    var workbench = {
        init: init,
        cycleTrystDensity: cycleTrystDensity,
        applyDensity: applyDensity,
        toggleTrystSidebar: toggleTrystSidebar,
        toggleTrystInspector: toggleTrystInspector,
        setInspectorTab: setInspectorTab,
        refreshInspector: refreshInspector,
        refreshEnvironmentStatus: refreshEnvironmentStatus,
        loadDashboardRuntimeModels: loadDashboardRuntimeModels,
        applyQuickFilter: applyQuickFilter,
        clearQuickFilter: clearQuickFilter,
        filterProjects: filterProjects,
        filterReviews: filterReviews,
        enhanceTables: enhanceTables,
        renderInspector: renderInspector
    };
    window.trystWorkbench = workbench;

    // Global functions referenced by inline HTML handlers.
    window.cycleTrystDensity = cycleTrystDensity;
    window.toggleTrystSidebar = toggleTrystSidebar;
    window.toggleTrystInspector = toggleTrystInspector;
    window.setInspectorTab = setInspectorTab;
    window.loadDashboardRuntimeModels = loadDashboardRuntimeModels;

    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', init);
    } else {
        init();
    }
})();
