// Роли цвета Material 3 из одного базового цвета для ui/theme/Theme.kt.
//   cd tools && npm install --no-save @material/material-color-utilities@0.4.0
//   node theme-colors.mjs '#006B5F'
import { register } from 'node:module';

register('./mcu-resolve.mjs', import.meta.url);
const { Hct, SchemeTonalSpot, MaterialDynamicColors, hexFromArgb, argbFromHex } =
    await import('@material/material-color-utilities');

const roles = [
    'primary', 'onPrimary', 'primaryContainer', 'onPrimaryContainer', 'inversePrimary',
    'secondary', 'onSecondary', 'secondaryContainer', 'onSecondaryContainer',
    'tertiary', 'onTertiary', 'tertiaryContainer', 'onTertiaryContainer',
    'background', 'onBackground', 'surface', 'onSurface', 'surfaceVariant', 'onSurfaceVariant',
    'surfaceTint', 'inverseSurface', 'inverseOnSurface', 'error', 'onError', 'errorContainer', 'onErrorContainer',
    'outline', 'outlineVariant', 'scrim', 'surfaceBright', 'surfaceContainer', 'surfaceContainerHigh',
    'surfaceContainerHighest', 'surfaceContainerLow', 'surfaceContainerLowest', 'surfaceDim',
];
const colors = new MaterialDynamicColors();
const seed = Hct.fromInt(argbFromHex(process.argv[2] ?? '#006B5F'));
for (const dark of [false, true]) {
    const scheme = new SchemeTonalSpot(seed, dark, 0.0);
    console.log(dark ? 'DARK' : 'LIGHT');
    for (const role of roles) {
        const hex = hexFromArgb(colors[role]().getArgb(scheme)).slice(1).toUpperCase();
        console.log(`    ${role} = Color(0xFF${hex}),`);
    }
}
