// @takx-reactive/sdk, ported from @atak-reactive/sdk with the same export names (docs/decisions/
// 0000-sdk-lives-in-takx-reactive.md). This is the core from #9: the version handshake and events. Phase 2 ports
// the rest.

// Bridge functions
export { SDK_VERSION, isNative, getVersionInfo, type VersionInfo } from './bridge';

// Event system
export { on, off } from './events';
