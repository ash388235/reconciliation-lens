'use strict';
/* Runs every e2e scenario. Usage: node src/test/e2e/run-all.js [ui|security] */
const {finish} = require('./lib');
(async () => {
  const which = process.argv[2];
  if (!which || which === 'ui') await require('./ui.e2e').run();
  if (!which || which === 'security') await require('./security.e2e').run();
  await finish();
})();
