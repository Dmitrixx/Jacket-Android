import Manifest from './manifest'
import Utils from '../utils/utils'
import ru from '../lang/ru'

// Russian is the only supported locale in this Android build.
// Keep the public Lampa translation API stable for existing modules.
const langs = { ru }
const keys = { ru: 'Русский' }

function translate(name){
    name = name + ''

    let result
    if(name.indexOf('#{') >= 0){
        result = name.replace(/#{([a-z_0-9-]+)}/g, function(match, key){
            return langs.ru[key] || key
        })
    }
    else{
        result = langs.ru[name] || name
    }

    result = result.replace(/{site}/g, Manifest.cub_site)
    result = result.replace(/{mirror}/g, Utils.protocol() + Manifest.cub_domain)

    return result
}

/** Add only Russian strings supplied by an extension. */
function add(data){
    if(!data || typeof data !== 'object') return
    for(let name in data){
        const translations = data[name]
        if(translations && typeof translations.ru === 'string'){
            langs.ru[name] = translations.ru
        }
    }
}

/** Preserve the upstream method but ignore non-Russian language packs. */
function AddTranslation(code, data){
    if(code !== 'ru' || !data || typeof data !== 'object') return
    Object.assign(langs.ru, data)
}

/** Dynamic language registration is intentionally disabled. */
function addCodes(){}

function codes(){
    return { ru: 'Русский' }
}

function selected(check_codes){
    return Array.isArray(check_codes) && check_codes.indexOf('ru') >= 0
}

export default {
    translate,
    add,
    codes,
    addCodes,
    AddTranslation,
    selected
}
