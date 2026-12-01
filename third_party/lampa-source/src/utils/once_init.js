/**
 * Wrap an initializer so it runs at most once.
 *
 * This helper intentionally has no imports: several Lampa modules are loaded
 * through Api -> Favorite -> Utils, so reading Utils.onceInit while Utils is
 * still being evaluated can crash the entire client.
 */
export default function onceInit(func) {
    let inited = false;

    return function (...args) {
        if (inited) return;

        inited = true;

        return func(...args);
    };
}
