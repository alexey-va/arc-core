"use strict";

// PrismarineJS/minecraft-data#1348 includes #1345 and the corrected attribute IDs.
// The data repository has no npm package. Keep the published JS loader, add only
// the missing PC version and features, then rebuild its normal lazy index.
const { execFileSync } = require("node:child_process");
const { createHash } = require("node:crypto");
const fs = require("node:fs");
const path = require("node:path");

const revision = "d94e06a1067d6b3c33fe6a70ccd91f60d3e5ff4d";
const digest = "17f023ca77362bb2f3f78a5aee4f7fb5ac2fc61d3f57cd128930786483294614";
// npm runs postinstall from the consumer's E2E package, not the action checkout.
const local = require("node:module").createRequire(path.join(process.cwd(), "package.json"));
const root = path.dirname(local.resolve("minecraft-data/package.json"));
const archive = path.join(root, ".cache", `minecraft-data-${revision}.tgz`);
const data = path.join(root, "minecraft-data", "data");

async function install() {
  if (local("minecraft-data/package.json").version !== "3.120.0") {
    throw new Error("Stale Minecraft data. Run npm ci in the E2E directory before retrying.");
  }
  const valid = bytes => createHash("sha256").update(bytes).digest("hex") === digest;
  if (!fs.existsSync(archive) || !valid(fs.readFileSync(archive))) {
    const response = await fetch(`https://codeload.github.com/lantern-eight/minecraft-data/tar.gz/${revision}`,
      { signal: AbortSignal.timeout(120_000) });
    if (!response.ok) throw new Error(`minecraft-data download failed with HTTP ${response.status}`);
    const bytes = Buffer.from(await response.arrayBuffer());
    if (!valid(bytes)) throw new Error("minecraft-data 26.3 archive SHA-256 mismatch");
    fs.mkdirSync(path.dirname(archive), { recursive: true });
    fs.writeFileSync(archive, bytes);
  }

  const prefix = `minecraft-data-${revision}/data`;
  execFileSync("tar", ["-xzf", archive, "--strip-components=2",
    `${prefix}/pc/26.3`, `${prefix}/pc/1.20.3/windows.json`, `${prefix}/pc/common/features.json`], { cwd: data });
  const paths = require(path.join(data, "dataPaths.json"));
  const upstream = JSON.parse(execFileSync("tar", ["-xOzf", archive, `${prefix}/dataPaths.json`]));
  paths.pc["26.3"] = upstream.pc["26.3"];
  fs.writeFileSync(path.join(data, "dataPaths.json"), JSON.stringify(paths));
  const versions = path.join(data, "pc/common/versions.json");
  fs.writeFileSync(versions, JSON.stringify([...new Set([...require(versions), "26.3"])]));
  execFileSync(process.execPath, ["bin/generate_data.js"], { cwd: root });
  const version = local("minecraft-data")("26.3")?.version;
  if (version?.version !== 777 || version.dataVersion !== 5023) {
    throw new Error("Missing Minecraft 26.3 protocol 777 / data version 5023");
  }
  if (!local("mineflayer").testedVersions.includes("26.3") ||
      !local("minecraft-protocol").supportedVersions.includes("26.3")) {
    throw new Error("Stale Mineflayer or protocol library. Run npm ci in the E2E directory.");
  }
  console.log("Installed Minecraft 26.3 client data (protocol 777)");
}

install().catch(error => {
  console.error(error.message);
  process.exitCode = 1;
});
