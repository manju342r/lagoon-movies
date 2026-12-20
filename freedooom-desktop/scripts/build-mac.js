#!/usr/bin/env node
'use strict'

const arch = process.env.MAC_ARCH || (process.arch === 'arm64' ? 'arm64' : 'x64')
if (!process.env.CSC_LINK && !process.env.CSC_NAME) {
  process.env.CSC_IDENTITY_AUTO_DISCOVERY = 'false'
}
process.argv = [process.argv[0], process.argv[1], '--mac', 'dmg', `--${arch}`, '--publish', 'never']
require('electron-builder/out/cli/cli')
