/*
 * Native WebView bridge for the unmodified Lampa client.
 * Loads Lampac's official Lampa plugin from the app-private loopback server.
 */
(function () {
    var base = window.__LAMPA_LAMPAC_URL__ || 'http://127.0.0.1:9118';
    var attempts = 0;
    var retryTimer = null;

    // Keep the app's requested TV profile after Lampac's upstream
    // lampainit.js bootstrap (which otherwise re-enables the community feed).
    function enforceDisabledCommunityFeatures() {
        var settings = window.lampa_settings || (window.lampa_settings = {});
        settings.feed = false;
        settings.disable_features = settings.disable_features || {};
        settings.disable_features.friends = true;
        settings.disable_features.shots = true;
    }

    enforceDisabledCommunityFeatures();

    function reportLampacState(state) {
        try {
            if (window.AndroidJS && AndroidJS.setLampacState) {
                AndroidJS.setLampacState(state);
            }
        } catch (error) {
            console.warn('Lampa: could not update local Lampac status', error);
        }
    }

    // Add the refresh control through Lampa's own Head API. This places it
    // alongside the native header actions and makes it focusable by TV remotes.
    var refreshButtonAttempts = 0;

    function registerHeadRefreshButton() {
        if (window.__LAMPA_ANDROID_HEAD_REFRESH_REGISTERED__) return;

        var lampa = window.Lampa;
        var head = lampa && lampa.Head;
        if (!window.AndroidJS || !head ||
            typeof head.addIcon !== 'function' ||
            typeof head.render !== 'function' ||
            !head.render()) {
            if (refreshButtonAttempts++ < 120) {
                window.setTimeout(registerHeadRefreshButton, 250);
            }
            return;
        }

        var icon = '<svg viewBox="0 0 24 24" width="24" height="24" xmlns="http://www.w3.org/2000/svg">' +
            '<path fill="currentColor" d="M17.65 6.35A7.95 7.95 0 0 0 12 4V1L7 6l5 5V7a5 5 0 1 1-4.9 6H5.08A7 7 0 1 0 17.65 6.35Z"/>' +
            '</svg>';

        var button = head.addIcon(icon, function () {
            window.location.reload();
        });

        if (!button || typeof button.attr !== 'function') {
            if (refreshButtonAttempts++ < 120) {
                window.setTimeout(registerHeadRefreshButton, 250);
            }
            return;
        }

        button
            .addClass('jacket-lampa-refresh')
            .attr('title', 'Перезагрузить Lampa')
            .attr('aria-label', 'Перезагрузить Lampa');

        window.__LAMPA_ANDROID_HEAD_REFRESH_REGISTERED__ = true;
    }

    function loadLampacPlugin() {
        if (window.__LAMPA_LAMPAC_PLUGIN_LOADED__) {
            enforceDisabledCommunityFeatures();
            reportLampacState('connected');
            return;
        }

        // New Android hosts expose the actual embedded-server state. Do not
        // hit a stopped loopback server until the user starts Lampac.
        if (window.AndroidJS && typeof AndroidJS.isLampacRunning === 'function') {
            var running = false;
            try {
                running = AndroidJS.isLampacRunning() === true;
            } catch (error) {
                running = false;
            }
            if (!running) {
                reportLampacState('stopped');
                retryTimer = window.setTimeout(function () {
                    retryTimer = null;
                    loadLampacPlugin();
                }, 5000);
                return;
            }
        }

        reportLampacState('connecting');
        retryTimer = null;

        var script = document.createElement('script');
        script.async = true;
        // /online.js is only the VOD source plugin. /lampainit.js is the
        // official Lampac bootstrap that registers all configured client
        // plugins (JacRed, TMDB/CUB proxy, Online, SISI, TorrServer, etc.).
        script.src = base + '/lampainit.js?client=lampa-android';
        script.onload = function () {
            window.__LAMPA_LAMPAC_PLUGIN_LOADED__ = true;
            enforceDisabledCommunityFeatures();
            reportLampacState('connected');
        };
        script.onerror = function () {
            script.remove();
            attempts += 1;
            if (attempts < 120) {
                retryTimer = window.setTimeout(function () {
                    retryTimer = null;
                    loadLampacPlugin();
                }, 5000);
            } else {
                reportLampacState('unavailable');
            }
        };
        document.head.appendChild(script);
    }

    var settingsAttempts = 0;

    function registerLampacSettings() {
        if (window.__LAMPA_ANDROID_LAMPAC_SETTINGS_REGISTERED__) return;

        // Only expose this section when the native APK has the matching bridge.
        // This keeps standalone Lampa web-bundle updates compatible with older APKs.
        if (!window.AndroidJS || typeof AndroidJS.openLampacSettings !== 'function') {
            if (settingsAttempts++ < 120) {
                window.setTimeout(registerLampacSettings, 250);
            }
            return;
        }

        var lampa = window.Lampa;
        if (!lampa || !lampa.SettingsApi || typeof lampa.SettingsApi.addComponent !== 'function') {
            if (settingsAttempts++ < 120) {
                window.setTimeout(registerLampacSettings, 250);
            }
            return;
        }

        lampa.SettingsApi.addComponent({
            component: 'jacket_lampac',
            name: 'Lampac',
            after: 'player',
            icon: '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="white" d="M19.14 12.94a7.5 7.5 0 0 0 .05-.94 7.5 7.5 0 0 0-.05-.94l2.03-1.58a.5.5 0 0 0 .12-.64l-1.92-3.32a.5.5 0 0 0-.61-.22l-2.39.96a7.28 7.28 0 0 0-1.63-.94L14.38 2.8a.49.49 0 0 0-.49-.4h-3.84a.49.49 0 0 0-.49.4L9.2 5.32c-.59.23-1.14.55-1.63.94l-2.39-.96a.5.5 0 0 0-.61.22L2.65 8.84a.5.5 0 0 0 .12.64L4.8 11.06a7.5 7.5 0 0 0-.05.94 7.5 7.5 0 0 0 .05.94l-2.03 1.58a.5.5 0 0 0-.12.64l1.92 3.32a.5.5 0 0 0 .61.22l2.39-.96c.49.39 1.04.71 1.63.94l.36 2.52a.49.49 0 0 0 .49.4h3.84a.49.49 0 0 0 .49-.4l.36-2.52c.59-.23 1.14-.55 1.63-.94l2.39.96a.5.5 0 0 0 .61-.22l1.92-3.32a.5.5 0 0 0-.12-.64l-2.03-1.58ZM12 15.5a3.5 3.5 0 1 1 0-7 3.5 3.5 0 0 1 0 7Z"/></svg>'
        });

        lampa.SettingsApi.addParam({
            component: 'jacket_lampac',
            param: {
                name: 'jacket_lampac_open_controls',
                type: 'button'
            },
            field: {
                name: 'Открыть управление Lampac',
                description: 'Запуск и остановка сервера, обновления Lampa и Lampac, управление модулями.'
            },
            onChange: function () {
                AndroidJS.openLampacSettings();
            }
        });

        window.__LAMPA_ANDROID_LAMPAC_SETTINGS_REGISTERED__ = true;
    }

    var nativeSettingsAttempts = 0;

    function registerAdditionalSettings() {
        if (window.__LAMPA_ANDROID_ADBLOCK_SETTINGS_REGISTERED__ &&
            window.__LAMPA_ANDROID_BYEDPI_SETTINGS_REGISTERED__) return;

        // Keep old standalone Lampa web bundles compatible with APKs that do not
        // provide the new native bridges yet.
        if (!window.AndroidJS ||
            typeof AndroidJS.openAdBlockSettings !== 'function' ||
            typeof AndroidJS.openByeDpi !== 'function') {
            if (nativeSettingsAttempts++ < 120) {
                window.setTimeout(registerAdditionalSettings, 250);
            }
            return;
        }

        var lampa = window.Lampa;
        if (!lampa || !lampa.SettingsApi ||
            typeof lampa.SettingsApi.addComponent !== 'function') {
            if (nativeSettingsAttempts++ < 120) {
                window.setTimeout(registerAdditionalSettings, 250);
            }
            return;
        }

        if (!window.__LAMPA_ANDROID_ADBLOCK_SETTINGS_REGISTERED__) {
            lampa.SettingsApi.addComponent({
                component: 'jacket_adblock',
                name: 'Блокировка рекламы',
                after: 'jacket_lampac',
                icon: '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="white" d="M12 2 4 5v6c0 5.1 3.4 9.8 8 11 4.6-1.2 8-5.9 8-11V5l-8-3Zm0 3.1 5 1.9v4c0 3.9-2.4 7.3-5 8.5-2.6-1.2-5-4.6-5-8.5V7l5-1.9Zm-1 3.4v5h2v-5h-2Zm0 6.5v2h2v-2h-2Z"/></svg>'
            });
            lampa.SettingsApi.addParam({
                component: 'jacket_adblock',
                param: {
                    name: 'jacket_adblock_open',
                    type: 'button'
                },
                field: {
                    name: 'Настройки блокировки рекламы',
                    description: 'Фильтрация известных рекламных доменов и трекеров в Lampa WebView.'
                },
                onChange: function () {
                    AndroidJS.openAdBlockSettings();
                }
            });
            window.__LAMPA_ANDROID_ADBLOCK_SETTINGS_REGISTERED__ = true;
        }

        if (!window.__LAMPA_ANDROID_BYEDPI_SETTINGS_REGISTERED__) {
            lampa.SettingsApi.addComponent({
                component: 'jacket_byedpi',
                name: 'ByeByeDPI',
                after: 'jacket_adblock',
                icon: '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="white" d="M12 2a10 10 0 1 0 0 20 10 10 0 0 0 0-20Zm1 17.9V18h-2v1.9A8 8 0 0 1 4.1 13H6v-2H4.1A8 8 0 0 1 11 4.1V6h2V4.1a8 8 0 0 1 6.9 6.9H18v2h1.9a8 8 0 0 1-6.9 6.9ZM8 12h8v2H8z"/></svg>'
            });
            lampa.SettingsApi.addParam({
                component: 'jacket_byedpi',
                param: {
                    name: 'jacket_byedpi_open',
                    type: 'button'
                },
                field: {
                    name: 'Открыть ByeByeDPI',
                    description: 'Запуск, остановка и настройки обхода DPI. Для режима VPN Android запросит системное разрешение.'
                },
                onChange: function () {
                    AndroidJS.openByeDpi();
                }
            });
            window.__LAMPA_ANDROID_BYEDPI_SETTINGS_REGISTERED__ = true;
        }
    }

    function observePlayer() {
        var player = window.Lampa && window.Lampa.Player;
        if (!player || !player.listener || !window.AndroidJS) {
            window.setTimeout(observePlayer, 250);
            return;
        }
        if (player.__lampaAndroidBridgeInstalled) return;
        player.__lampaAndroidBridgeInstalled = true;
        player.listener.follow('start', function () {
            AndroidJS.setPlayerOpen(true);
        });
        player.listener.follow('close', function () {
            AndroidJS.setPlayerOpen(false);
        });
        AndroidJS.setPlayerOpen(Boolean(player.opened && player.opened()));
    }

    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', loadLampacPlugin, { once: true });
    } else {
        loadLampacPlugin();
    }
    observePlayer();
    registerLampacSettings();
    registerAdditionalSettings();
    registerHeadRefreshButton();

    window.addEventListener('beforeunload', function () {
        if (retryTimer) window.clearTimeout(retryTimer);
    });
})();
