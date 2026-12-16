/* Shared validation, safe filenames, and token stripping. No network calls run here. */
globalThis.EmbyDownload = (() => {
  "use strict";

  const extensions = new Set([
    "mp4", "mkv", "m4v", "webm", "avi", "mov", "wmv", "mpeg", "mpg",
    "ts", "m2ts", "mts", "flv", "ogv", "vob", "3gp", "asf", "wtv",
  ]);

  const credentialParams = new Set(["api_key", "apikey", "x-emby-token", "access_token", "accesstoken", "token"]);

  const iso639Aliases = {
    ar: "ara", arb: "ara", en: "eng", fr: "fra", fre: "fra", de: "deu", ger: "deu",
    es: "spa", ja: "jpn", ko: "kor", zh: "zho", chi: "zho", ru: "rus", pt: "por",
    it: "ita", tr: "tur", nl: "nld", dut: "nld", pl: "pol", sv: "swe", fa: "fas",
    per: "fas", hi: "hin", id: "ind", uk: "ukr", el: "ell", gre: "ell", cs: "ces",
    cze: "ces", ro: "ron", rum: "ron", sk: "slk", slo: "slk", ms: "msa", may: "msa",
  };

  function canonicalLanguage(code) {
    if (!code || typeof code !== "string") return "";
    const short = code.trim().toLowerCase().split(/[-_]/)[0];
    if (!short || short === "und") return "";
    return iso639Aliases[short] || short;
  }

  function safeStem(title) {
    let name = String(title || "Emby video").normalize("NFC")
      .replace(/[\u0000-\u001f\u007f<>:"/\\|?*]/g, " ")
      .replace(/[\u202a-\u202e\u2066-\u2069]/g, "")
      .replace(/\s+/g, " ")
      .replace(/^[.\s]+|[.\s]+$/g, "");
    name = Array.from(name || "Emby video").slice(0, 150).join("").trim();
    if (/^(con|prn|aux|nul|com[1-9]|lpt[1-9])(?:\.|$)/i.test(name)) name = `_${name}`;
    return name || "Emby video";
  }

  function filename(title, container) {
    const ext = String(container || "").toLowerCase().split(",")[0].trim();
    const stem = safeStem(title);
    return `${stem}${extensions.has(ext) ? `.${ext}` : ""}`;
  }

  function subtitleFilename(title, track) {
    const stem = safeStem(title);
    const lang = canonicalLanguage(track?.canonicalLanguage || track?.language) || "und";
    const forced = track?.forced ? ".forced" : "";
    const idx = Number.isInteger(track?.index) ? `.${track.index}` : "";
    return `${stem}.${lang}${forced}${idx}.srt`;
  }

  function stripTokenParams(url) {
    for (const key of [...url.searchParams.keys()]) {
      if (credentialParams.has(key.toLowerCase())) url.searchParams.delete(key);
    }
    return url;
  }

  function withoutTokenPath(rawPath) {
    if (typeof rawPath !== "string" || !rawPath.startsWith("/") || rawPath.startsWith("//")) return "";
    const qIndex = rawPath.indexOf("?");
    const pathPart = qIndex === -1 ? rawPath : rawPath.slice(0, qIndex);
    if (qIndex === -1) return pathPart;
    const kept = rawPath.slice(qIndex + 1).split("&").filter(part => {
      if (!part) return false;
      const eq = part.indexOf("=");
      const key = (eq === -1 ? part : part.slice(0, eq)).toLowerCase();
      return !credentialParams.has(key);
    });
    return kept.length ? `${pathPart}?${kept.join("&")}` : pathPart;
  }

  function downloadOptions(snapshot, incognito = false) {
    if (snapshot.status !== "ready") throw new Error("No downloadable video is selected.");
    const url = new URL(snapshot.downloadUrl);
    const server = new URL(snapshot.serverAddress);
    if (!["http:", "https:"].includes(url.protocol) || url.origin !== server.origin ||
        url.username || url.password || url.hash) {
      throw new Error("Emby returned an invalid download address.");
    }
    const match = url.pathname.match(/\/Videos\/([^/]+)\/stream\/?$/i);
    const params = [...url.searchParams.entries()];
    const staticParams = params.filter(([key]) => key.toLowerCase() === "static");
    const sourceParams = params.filter(([key]) => key.toLowerCase() === "mediasourceid");
    if (!match || decodeURIComponent(match[1]) !== String(snapshot.itemId) ||
        staticParams.length !== 1 || staticParams[0][1].toLowerCase() !== "true" ||
        (snapshot.mediaSourceId && (sourceParams.length !== 1 || sourceParams[0][1] !== snapshot.mediaSourceId)) ||
        params.some(([key, value]) => key.toLowerCase() === "starttimeticks" && value !== "0")) {
      throw new Error("Emby returned an invalid full-file streaming endpoint.");
    }
    const token = snapshot.accessToken;
    if (typeof token !== "string" || !token || /[\r\n]/.test(token)) {
      throw new Error("Sign in to your Emby server again.");
    }
    stripTokenParams(url);
    return {
      url: url.href,
      filename: filename(snapshot.title, snapshot.container),
      headers: [{name: "X-Emby-Token", value: token}],
      saveAs: true,
      conflictAction: "uniquify",
      allowHttpErrors: false,
      incognito,
    };
  }

  function publicSnapshot(snapshot) {
    const subtitles = Array.isArray(snapshot.subtitles)
      ? snapshot.subtitles.map(track => ({
          index: Number(track.index),
          language: String(track.language || ""),
          canonicalLanguage: canonicalLanguage(track.canonicalLanguage || track.language),
          label: String(track.label || `Subtitles ${Number(track.index) + 1}`),
          codec: String(track.codec || ""),
          default: Boolean(track.default),
          forced: Boolean(track.forced),
          external: Boolean(track.external),
        }))
      : [];

    return {
      status: snapshot.status,
      title: snapshot.title || "",
      detail: snapshot.detail || "",
      container: snapshot.container || "",
      size: Number(snapshot.size) || 0,
      itemId: snapshot.itemId || "",
      itemType: snapshot.itemType || "",
      mediaSourceId: snapshot.mediaSourceId || "",
      context: snapshot.context || "playback",
      serverId: snapshot.serverId || "",
      chunkKind: snapshot.chunkRecipe?.kind || "",
      chunkDetail: snapshot.status === "ready" ? "Original file, audio, and embedded subtitles preserved" : "",
      subtitles,
      pictureSubtitleCount: Number(snapshot.pictureSubtitleCount) || 0,
      batchEligible: Boolean(snapshot.batchEligible),
    };
  }

  function downloadError(reason) {
    if (reason === "SERVER_UNAUTHORIZED") return "Your Emby session expired. Sign in again and retry.";
    if (reason === "SERVER_FORBIDDEN") return "The server refused full-file streaming for this video.";
    if (reason === "USER_CANCELED") return "Download canceled.";
    if (reason === "SERVER_BAD_CONTENT") return "The server did not return a downloadable video.";
    return "The download was interrupted. Check Firefox Downloads and your server connection.";
  }

  return {
    canonicalLanguage,
    safeStem,
    filename,
    subtitleFilename,
    stripTokenParams,
    withoutTokenPath,
    downloadOptions,
    publicSnapshot,
    downloadError,
  };
})();
