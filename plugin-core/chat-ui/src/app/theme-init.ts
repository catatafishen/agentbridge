/**
 * Loaded synchronously in `<head>` so a saved light/dark choice is applied before the first paint
 * and the page never flashes the other theme. Kept separate from the app bundle, which is deferred.
 */
import {applyPreference, readPreference} from './theme';

applyPreference(readPreference());
