// Stands in for Herdr's built-in "gpui-kit" module, so its mods can be imported in tests.
const fail=(...a)=>{throw new Error('gpui-kit stub: '+JSON.stringify(a))};
export const View=class{};
export const div=fail;
export const svg=fail;
export const image=fail;
