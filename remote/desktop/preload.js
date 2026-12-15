// z:\ba-noi\desktop\preload.js
'use strict';

const { contextBridge } = require('electron');

contextBridge.exposeInMainWorld('desktopEnv', {
  platform: process.platform,
  versions: {
    electron: process.versions.electron,
    chrome: process.versions.chrome
  }
});
