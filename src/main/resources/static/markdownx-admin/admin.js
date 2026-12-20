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
        return r.json().catch(function() { showLoadError(); return null; });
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
    }).catch(showLoadError);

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
