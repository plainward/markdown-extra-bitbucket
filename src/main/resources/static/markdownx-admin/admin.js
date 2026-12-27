/* Settings page. A separate file because Bitbucket 10 does not allow inline scripts. */
(function() {
    var base = window.location.pathname.replace(/\/plugins\/servlet\/.*/, '');
    var restBase = base + '/rest/markdownx/1.0';
    document.getElementById('back-link').href = base + '/plugins/servlet/upm';

    function api(method, path, body) {
        var opts = { method: method, credentials: 'same-origin', headers: { 'Accept': 'application/json' } };
        if (body) {
            opts.headers['Content-Type'] = 'application/json';
            opts.body = JSON.stringify(body);
        }
        return fetch(restBase + path, opts);
    }

    function showLoadError() {
        document.getElementById('loading').style.display = 'none';
        document.getElementById('error-load').style.display = 'block';
    }

    // Load settings
    api('GET', '/settings').then(function(r) {
        if (r.status === 403) {
            document.getElementById('loading').style.display = 'none';
            document.getElementById('error-auth').style.display = 'block';
            return null;
        }
        if (!r.ok) {
            showLoadError();
            return null;
        }
        return r.json().then(function(s) {
            // Without all three switches the form would show, and save, everything as off.
            if (!s || typeof s.mermaidEnabled !== 'boolean' || typeof s.plantumlEnabled !== 'boolean'
                    || typeof s.mathEnabled !== 'boolean') {
                showLoadError();
                return null;
            }
            return s;
        }, function() { showLoadError(); return null; });
    }).then(function(s) {
        if (!s) return;
        document.getElementById('loading').style.display = 'none';
        document.getElementById('content').style.display = 'block';

        var toggles = document.querySelectorAll('.toggle');
        for (var i = 0; i < toggles.length; i++) {
            var t = toggles[i];
            if (s[t.dataset.key]) t.classList.add('on');
            t.addEventListener('click', function() { this.classList.toggle('on'); });
        }
        document.getElementById('mermaidTheme').value = s.mermaidTheme || 'default';
        document.getElementById('plantumlSecondsPerUser').value = s.plantumlSecondsPerUser || 60;
    }).catch(showLoadError);

    // Is there enough memory on the server for PlantUML?
    api('GET', '/plantuml/status').then(function(r) { return r.ok ? r.json() : null; }).then(function(m) {
        if (!m) return;
        var el = document.getElementById('plantuml-status');
        var gb = function(mb) { return (mb / 1024).toFixed(1) + ' GB'; };
        if (m.freeMb < 0) {
            el.textContent = 'PlantUML diagrams are NOT drawn: the free memory of this server cannot be determined. PlantUML needs Linux.';
            el.style.color = '#bf2600';
            el.style.fontWeight = '600';
        } else if (m.enough) {
            el.textContent = 'Memory: enough. Free ' + gb(m.freeMb) + ', needed ' + gb(m.neededMb) + '.';
        } else {
            el.textContent = 'PlantUML diagrams are NOT drawn: free memory ' + gb(m.freeMb) + ', needed ' + gb(m.neededMb)
                + '. Give the server more memory or lower the heap limit (-Xmx) of Bitbucket.';
            el.style.color = '#bf2600';
            el.style.fontWeight = '600';
        }
    }).catch(function() { /* the status is only a hint */ });

    // Save
    document.getElementById('save-btn').addEventListener('click', function() {
        var settings = { mermaidTheme: document.getElementById('mermaidTheme').value };
        var toggles = document.querySelectorAll('.toggle');
        for (var i = 0; i < toggles.length; i++) {
            settings[toggles[i].dataset.key] = toggles[i].classList.contains('on');
        }
        var el = document.getElementById('status');
        function showSaveError(msg) {
            el.style.display = '';
            el.className = 'error';
            el.textContent = msg || 'Failed to save settings';
        }
        var seconds = Number(document.getElementById('plantumlSecondsPerUser').value);
        if (seconds % 1 !== 0 || seconds < 10 || seconds > 600) {
            showSaveError('The PlantUML drawing time must be a whole number from 10 to 600');
            return;
        }
        settings.plantumlSecondsPerUser = seconds;
        api('PUT', '/settings', settings).then(function(r) {
            if (r.ok) {
                el.style.display = '';
                el.className = 'success';
                el.textContent = 'Settings saved successfully';
                setTimeout(function() { el.style.display = 'none'; }, 3000);
            } else if (r.status === 403) {
                showSaveError('System admin access required to save settings');
            } else {
                showSaveError('Failed to save settings (HTTP ' + r.status + ')');
            }
        }).catch(function() {
            showSaveError('Network error while saving settings');
        });
    });
})();
