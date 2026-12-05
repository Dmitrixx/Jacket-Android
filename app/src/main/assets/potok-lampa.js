(function () {
    'use strict';

    if (window.lampac_potok_lampa_plugin) return;
    window.lampac_potok_lampa_plugin = true;

    var BASE = '{localhost}/';
    var TIMEOUT = 25000;
    var WATCHDOG = 28000;

    function account(url) {
        url = String(url || '');
        var email = Lampa.Storage.get('account_email', '');
        var uid = Lampa.Storage.get('lampac_unic_id', '');
        var token = '{token}';

        if (email && url.indexOf('account_email=') < 0)
            url = Lampa.Utils.addUrlComponent(url, 'account_email=' + encodeURIComponent(email));
        if (uid && url.indexOf('uid=') < 0)
            url = Lampa.Utils.addUrlComponent(url, 'uid=' + encodeURIComponent(uid));
        if (token && token !== '{token}' && url.indexOf('token=') < 0)
            url = Lampa.Utils.addUrlComponent(url, 'token=' + encodeURIComponent(token));

        return url;
    }

    function addParam(url, name, value) {
        if (value === undefined || value === null || String(value) === '') return url;
        return Lampa.Utils.addUrlComponent(url, name + '=' + encodeURIComponent(String(value)));
    }

    function potokUrl(url) {
        if (url.indexOf('initial=potok') < 0) url = addParam(url, 'initial', 'potok');
        return account(url);
    }

    function mediaParams(movie) {
        movie = movie || {};

        var date = movie.year || movie.release_date || movie.first_air_date || movie.subtitle || '';
        var yearMatch = String(date).match(/\d{4}/);
        var source = movie.source || Lampa.Storage.get('source', 'tmdb');
        var isSerial = movie.media_type === 'tv' || movie.type === 'tv' ||
            !!movie.first_air_date || !!movie.original_name ||
            (!movie.title && !!movie.name);
        var tmdbId = movie.tmdb_id || movie.tmdbId || movie.id || movie.mediaId || '';
        var imdbId = movie.imdb_id || movie.imdbId || '';

        return {
            id: movie.id || tmdbId,
            tmdb_id: tmdbId,
            life: 'false',
            imdb_id: imdbId,
            kinopoisk_id: movie.kinopoisk_id || movie.kp_id || movie.kpId || '',
            title: movie.title || movie.name || '',
            original_title: movie.original_title || movie.original_name || movie.originalTitle || movie.title || movie.name || '',
            original_language: movie.original_language || '',
            serial: movie.serial !== undefined ? movie.serial : (isSerial ? '1' : '0'),
            year: yearMatch ? yearMatch[0] : '',
            source: source,
            external_ids: imdbId ? '' : 'true',
            rjson: 'true'
        };
    }

    function appendMediaParams(url, movie) {
        var params = mediaParams(movie);
        Object.keys(params).forEach(function (key) {
            if (url.indexOf(key + '=') < 0) url = addParam(url, key, params[key]);
        });
        return potokUrl(url);
    }

    function requestJson(url, success, failure) {
        var network = new Lampa.Reguest();
        var finished = false;
        var started = Date.now();
        var timer = setTimeout(function () {
            finish(new Error('Тайм-аут запроса к Lampac (' + Math.round((Date.now() - started) / 1000) + ' с)'));
        }, WATCHDOG);

        function finish(error, data) {
            if (finished) return;
            finished = true;
            clearTimeout(timer);
            if (error) {
                if (failure) failure(error);
            } else if (success) {
                success(null, data);
            }
        }

        network.timeout(TIMEOUT);
        try {
            network.quiet(potokUrl(url), function (json) {
                if (typeof json === 'string') {
                    try { json = JSON.parse(json); }
                    catch (parseError) {
                        return finish(new Error('Lampac вернул некорректный JSON'));
                    }
                }
                finish(null, json);
            }, function (xhr, exception) {
                var message = '';
                try { message = network.errorDecode(xhr, exception); }
                catch (decodeError) { message = xhr && xhr.message ? xhr.message : 'Сетевая ошибка'; }
                var status = xhr && xhr.status ? ' (HTTP ' + xhr.status + ')' : '';
                finish(new Error(message + status));
            });
        } catch (error) {
            finish(error);
        }
    }

    function notifyError(error) {
        var message = error && error.message ? error.message : String(error || 'Неизвестная ошибка');
        Lampa.Noty.show('Поток: ' + message, { time: 8000 });
    }

    function selectList(title, entries, onSelect) {
        if (!entries || !entries.length) {
            Lampa.Noty.show('Поток: список пуст');
            return;
        }

        Lampa.Select.show({
            title: title,
            items: entries.map(function (item, index) {
                return {
                    title: item.title || item.name || item.translate || ('Вариант ' + (index + 1)),
                    item: item,
                    selected: index === 0
                };
            }),
            onSelect: function (choice) {
                if (choice && choice.item) onSelect(choice.item);
            },
            onBack: function () {
                Lampa.Controller.toggle('content');
            }
        });
    }

    function fetchEvents(movie, callback) {
        var url = BASE + 'lite/events';
        var params = mediaParams(movie);
        Object.keys(params).forEach(function (key) {
            url = addParam(url, key, params[key]);
        });

        requestJson(url, function (error, data) {
            if (error) return callback(error, []);
            if (data && !Array.isArray(data) && Array.isArray(data.data)) data = data.data;
            if (!Array.isArray(data)) {
                return callback(new Error('Lampac не вернул список источников'), []);
            }
            callback(null, data);
        }, callback);
    }

    function fetchSource(sourceUrl, movie, callback) {
        requestJson(appendMediaParams(sourceUrl, movie), callback);
    }

    function fetchNested(url, callback) {
        requestJson(url, callback);
    }

    function openSource(source, movie) {
        fetchSource(source.url, movie, function (error, data) {
            if (error) return notifyError(error);
            handleResponse(data, movie, source.name || source.title || 'Поток');
        });
    }

    function handleResponse(data, movie, sourceName) {
        if (!data || !data.type) {
            notifyError(new Error('Неизвестный формат ответа источника'));
            return;
        }

        if (data.type === 'movie') {
            selectFiles(data.data || [], movie, 'movie', sourceName);
            return;
        }

        if (data.type === 'season') {
            var seasons = data.data || [];
            selectList('Поток • ' + sourceName + ' • Сезон', seasons, function (season) {
                fetchNested(season.url, function (error, result) {
                    if (error) return notifyError(error);
                    handleResponse(result, movie, sourceName + ' • ' + (season.name || season.title || 'Сезон'));
                });
            });
            return;
        }

        if (data.type === 'episode') {
            var voices = data.voice || [];
            if (voices.length > 1) {
                var active = voices.filter(function (voice) { return voice.active; })[0] || voices[0];
                selectList('Поток • Озвучка', voices, function (voice) {
                    fetchNested(voice.url, function (error, result) {
                        if (error) return notifyError(error);
                        selectFiles(result.data || [], movie, 'episode', sourceName);
                    });
                });
            } else {
                selectFiles(data.data || [], movie, 'episode', sourceName);
            }
            return;
        }

        notifyError(new Error('Неподдерживаемый тип ответа: ' + data.type));
    }

    function selectFiles(files, movie, type, sourceName) {
        selectList(type === 'movie' ? 'Поток • Выбор качества' : 'Поток • Выбор серии', files, function (file) {
            playFile(file, movie, type, sourceName);
        });
    }

    function playFile(file, movie, type, sourceName) {
        var streamUrl = file.stream || file.url;

        function start(url) {
            if (!url) return notifyError(new Error('Источник не вернул ссылку на видео'));

            var video = {
                url: url,
                title: file.title || file.name || movie.title || movie.name || sourceName,
                quality: file.translate || file.quality || '',
                type: 'video'
            };

            if (type === 'episode') {
                video.season = file.s || file.season || 1;
                video.episode = file.e || file.episode || 1;
            }

            Lampa.Player.play(video);
            Lampa.Player.playlist([video]);
        }

        if (!file.stream && file.method === 'call' && file.url) {
            requestJson(file.url, function (error, response) {
                if (error) return notifyError(error);
                start(response && response.url);
            });
        } else {
            start(streamUrl);
        }
    }

    function openPotok(movie) {
        if (!movie) return notifyError(new Error('Не удалось определить карточку фильма'));

        var releaseEvents = function () {
            if (loadingEvents) {
                loadingEvents = false;
                Lampa.Loading.stop();
            }
        };
        var loadingEvents = true;

        try {
            Lampa.Loading.start();
            fetchEvents(movie, function (error, sources) {
                releaseEvents();
                if (error) return notifyError(error);

                if (!sources.length) {
                    return notifyError(new Error('Для этой карточки источники не найдены'));
                }

                selectList('Поток • Выбор источника', sources, function (source) {
                    if (!source.url) return notifyError(new Error('У источника отсутствует URL'));

                    var releaseSource = function () {
                        if (loadingSource) {
                            loadingSource = false;
                            Lampa.Loading.stop();
                        }
                    };
                    var loadingSource = true;

                    try {
                        Lampa.Loading.start();
                        fetchSource(source.url, movie, function (sourceError, data) {
                            releaseSource();
                            if (sourceError) return notifyError(sourceError);
                            handleResponse(data, movie, source.name || source.title || 'Поток');
                        });
                    } catch (sourceError) {
                        releaseSource();
                        notifyError(sourceError);
                    }
                });
            });
        } catch (error) {
            releaseEvents();
            notifyError(error);
        }
    }

    var buttonHtml = [
        '<div class="full-start__button selector view--potok potok--button" data-subtitle="Potok">',
        '  <svg viewBox="0 0 24 24" width="24" height="24" xmlns="http://www.w3.org/2000/svg">',
        '    <path fill="currentColor" d="M4 3.5v17l14-8.5z"/>',
        '  </svg>',
        '  <span>Поток</span>',
        '</div>'
    ].join('');

    function addButton(render, movie) {
        if (!render || !render.length || render.find('.potok--button').length) return;

        var button = $(buttonHtml);
        button.on('hover:enter', function () {
            openPotok(movie);
        });
        render.after(button);
    }

    Lampa.Listener.follow('full', function (event) {
        if (event.type === 'complite' && event.data && event.data.movie) {
            addButton(event.object.activity.render().find('.view--torrent'), event.data.movie);
        }
    });

    try {
        var active = Lampa.Activity.active();
        if (active && active.component === 'full' && active.card) {
            addButton(active.activity.render().find('.view--torrent'), active.card);
        }
    } catch (error) { }
})();
