// Stands in for Herdr's built-in "gpui-base" module, so its mods can be imported in tests.
const fail=(...a)=>{throw new Error('gpui-base stub: '+JSON.stringify(a))};
export const h_flex=fail;
export const v_flex=fail;
export const Input=fail;
export const InputState={new:fail};
export const Button={new:fail};
export const Scrollbar=fail;
export const ScrollHandle={new:fail};
