function init(){
    let domain = Lampa.Manifest.cub_site || 'cub.rip'
    
    Lampa.Lang.add({
        iptv_noprogram: {
            ru: 'Нет программы',

        },
        iptv_noload_playlist: {
            ru: 'К сожалению, загрузка плейлиста не удалась. Возможно, ваш провайдер заблокировал загрузку из внешних источников.',

        },
        iptv_select_playlist: {
            ru: 'Выберите плейлист',

        },
        iptv_all_channels: {
            ru: 'Все каналы',

        },
        iptv_add_fav: {
            ru: 'Добавить в избранное',

        },
        iptv_remove_fav: {
            ru: 'Убрать из избранного',

        },
        iptv_playlist_empty: {
            ru: 'К сожалению, на данный момент вы не добавили ни одного плейлиста. Чтобы начать просмотр контента, пожалуйста, перейдите на страницу <span class="iptv-link">'+domain+'/iptv</span> и добавьте хотя бы один плейлист.',

        },
        iptv_select_playlist_text: {
            ru: 'Для того чтобы добавить свой плейлист, вам необходимо перейти на сайт <span class="iptv-link">'+domain+'/iptv</span> и добавить плейлист от вашего провайдера.',

        },
        iptv_updated: {
            ru: 'Обновлено',

        },
        iptv_update: {
            ru: 'Обновление',

        },
        iptv_active: {
            ru: 'Активно',

        },
        iptv_yesterday: {
            ru: 'Вчера',

        },
        iptv_today: {
            ru: 'Сегодня',

        },
        iptv_tomorrow: {
            ru: 'Завтра',

        },
        iptv_loading: {
            ru: 'Метод загрузки',

        },
        iptv_params_cub: {
            ru: 'CUB',

        },
        iptv_params_lampa: {
            ru: 'Lampa',

        },
        iptv_remove_cache: {
            ru: 'Удалить кеш',

        },
        iptv_remove_cache_descr: {
            ru: 'Удалить плейлист из кеша',

        },
        iptv_params_always: {
            ru: 'Всегда',

        },
        iptv_params_hour: {
            ru: 'Каждый час',

        },
        iptv_params_hour12: {
            ru: 'Каждые 12 часов',

        },
        iptv_params_day: {
            ru: 'Ежедневно',

        },
        iptv_params_week: {
            ru: 'Еженедельно',

        },
        iptv_params_none: {
            ru: 'Никогда',

        },
        iptv_update_app_title: {
            ru: 'Обновите приложение',

        },
        iptv_update_app_text: {
            ru: 'К сожалению, для работы плагина необходимо обновить вашу лампу путем ее перезагрузки. Она устарела и без этой процедуры плагин не будет функционировать.',

        },
        iptv_param_sort_add: {
            ru: 'По добавлению',

        },
        iptv_param_sort_name: {
            ru: 'По названию',

        },
        iptv_param_sort_view: {
            ru: 'По просмотрам',

        },
        iptv_param_sort_favorite: {
            ru: 'Сортировать избранное',

        },
        iptv_premium: {
            ru: 'Доступ к некоторым функциям возможен только при наличии подписки <b>CUB Premium</b>',

        },
        iptv_param_save_favorite: {
            ru: 'Метод хранения избранного',

        },
        iptv_param_save_favorite_url: {
            ru: 'По адресу канала',

        },
        iptv_param_save_favorite_name: {
            ru: 'По названию канала',

        },
        iptv_param_use_db: {
            ru: 'Использовать базу данных',

        },
        iptv_param_guide: {
            ru: 'Телегид',

        },
        iptv_search_no_result: {
            ru: 'Нет результатов по запросу',

        },
        iptv_guide_status_update_wait: {
            ru: 'Идет процесс обновления, подождите...',

        },
        iptv_guide_status_update: {
            ru: 'Идет обновление',

        },
        iptv_guide_status_parsing: {
            ru: 'Парсинг',

        },
        iptv_guide_status_finish: {
            ru: 'Статус последнего обновления',

        },
        iptv_guide_status_channels: {
            ru: 'Каналов',

        },
        iptv_guide_status_date: {
            ru: 'обновлено',

        },
        iptv_guide_status_noupdates: {
            ru: 'Еще нет обновлений',

        },
        iptv_guide_error_link: {
            ru: 'Укажите ссылку на телегид',

        },
        iptv_param_guide_custom_title: {
            ru: 'Использовать свою ссылку',

        },
        iptv_param_guide_custom_descr: {
            ru: 'Укажите свою ссылку на телегид, если не хотите использовать телегид от CUB',

        },
        iptv_param_guide_url_descr: {
            ru: 'Укажите свою ссылку на телегид EPG',

        },
        iptv_param_guide_interval_title: {
            ru: 'Интервал обновления',

        },
        iptv_param_guide_interval_descr: {
            ru: 'Через сколько часов обновлять телегид',

        },
        iptv_param_guide_update_after_start: {
            ru: 'Обновить при запуске приложения',

        },
        iptv_param_guide_update_now: {
            ru: 'Обновить телегид',

        },
        iptv_param_guide_save_title: {
            ru: 'Число дней хранения',

        },
        iptv_param_guide_save_descr: {
            ru: 'Сколько дней хранить телегид в кэше',

        },
        iptv_param_guide_update_custom: {
            ru: 'Вручную',

        },
        iptv_need_update_app: {
            ru: 'Обновите приложение до последней версии',

        },
        iptv_channel_lock: {
            ru: 'Заблокировать',

        },
        iptv_channel_unlock: {
            ru: 'Разблокировать',

        },
        iptv_about_text: {
            ru: 'Удобное приложение IPTV – откройте доступ к множеству каналов, фильмам и сериалам прямо на вашем телевизоре. Интуитивный интерфейс, легкая навигация, и безграничные возможности развлечений на вашем большом экране. Ваш личный портал в мир цифрового телевидения!',

        },
        iptv_confirm_delete_playlist: {
            ru: 'Вы точно хотите удалить плейлист?',

        },
        iptv_cache_clear: {
            ru: 'Кеш удален',

        },
        iptv_playlist_deleted: {
            ru: 'Плейлист удален',

        },
        iptv_playlist_add_set_url: {
            ru: 'Укажите URL плейлиста',

        },
        iptv_playlist_add_new: {
            ru: 'Добавить новый плейлист',

        },
        iptv_playlist_url_changed: {
            ru: 'Ссылка изменена',

        },
        iptv_playlist_add_set_name: {
            ru: 'Укажите название плейлиста',

        },
        iptv_playlist_name_changed: {
            ru: 'Название изменено',

        },
        iptv_playlist_change_name: {
            ru: 'Изменить название',

        },
        iptv_param_view_in_main: {
            ru: 'Показывать каналы на главной',

        }
    })
}

export default {
    init
}
