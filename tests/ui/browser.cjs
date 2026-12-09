const path = require("node:path");
const {pathToFileURL} = require("node:url");

const dashboardDir = path.resolve(__dirname, "../..");
const staticDir = path.join(dashboardDir, "darkforest/web/static");
const {chromium} = require("playwright");

module.exports = {
  chromium,
  staticDir,
  indexUrl: pathToFileURL(path.join(staticDir, "index.html")).href,
};
