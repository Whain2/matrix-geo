// Пакет material-color-utilities 0.4.0 импортирует свои модули без расширения
// .js, и Node их не находит. Перехватчик повторяет поиск с .js.
export async function resolve(spec, ctx, next) {
    try {
        return await next(spec, ctx);
    } catch (e) {
        if (e.code === 'ERR_MODULE_NOT_FOUND' && spec.startsWith('.')) return next(spec + '.js', ctx);
        throw e;
    }
}
