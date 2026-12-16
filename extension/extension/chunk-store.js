/* IndexedDB chunk cache with ETag-bound checkpoint metadata so interrupted transfers can resume. */
globalThis.ChunkStore = class ChunkStore {
  constructor(id) {
    this.id = id;
    this.db = null;
  }

  async open() {
    this.db = await new Promise((resolve, reject) => {
      const request = indexedDB.open("emby-media-chunk-cache", 2);
      request.onupgradeneeded = () => {
        const db = request.result;
        if (!db.objectStoreNames.contains("parts")) db.createObjectStore("parts", {keyPath: "key"});
        if (!db.objectStoreNames.contains("meta")) db.createObjectStore("meta", {keyPath: "id"});
      };
      request.onsuccess = () => resolve(request.result);
      request.onerror = () => reject(new Error("Firefox could not open the chunk cache."));
    });
    // Prune scratch chunks older than 24 hours left behind by closed tabs.
    const cutoff = Date.now() - 86400000;
    await new Promise((resolve, reject) => {
      const tx = this.db.transaction(["parts", "meta"], "readwrite");
      tx.objectStore("parts").openCursor().onsuccess = event => {
        const cursor = event.target.result;
        if (!cursor) return;
        if (cursor.value.created < cutoff) cursor.delete();
        cursor.continue();
      };
      tx.objectStore("meta").openCursor().onsuccess = event => {
        const cursor = event.target.result;
        if (!cursor) return;
        if (cursor.value.updated < cutoff) cursor.delete();
        cursor.continue();
      };
      tx.oncomplete = resolve;
      tx.onerror = () => reject(new Error("Firefox could not clean its chunk cache."));
    });
    return this;
  }

  async existingIndexes(track, {total, etag, chunkSize}) {
    const saved = await new Promise((resolve, reject) => {
      const tx = this.db.transaction("meta", "readonly");
      const req = tx.objectStore("meta").get(this.id);
      req.onsuccess = () => resolve(req.result || null);
      req.onerror = () => reject(new Error("Firefox could not read chunk checkpoint metadata."));
    });
    if (!saved || saved.total !== total || saved.etag !== etag || saved.chunkSize !== chunkSize) {
      await this.clearPartsOnly();
      await this.writeMeta({id: this.id, total, etag, chunkSize, updated: Date.now()});
      return new Map();
    }
    return new Promise((resolve, reject) => {
      const found = new Map();
      const tx = this.db.transaction("parts", "readonly");
      const query = IDBKeyRange.bound([this.id, track, 0], [this.id, track, Number.MAX_SAFE_INTEGER]);
      tx.objectStore("parts").openCursor(query).onsuccess = event => {
        const cursor = event.target.result;
        if (!cursor) return;
        found.set(cursor.value.key[2], cursor.value.blob.size);
        cursor.continue();
      };
      tx.oncomplete = () => resolve(found);
      tx.onerror = () => reject(new Error("Firefox could not inspect cached chunks."));
    });
  }

  async writeMeta(record) {
    return new Promise((resolve, reject) => {
      const tx = this.db.transaction("meta", "readwrite");
      tx.objectStore("meta").put(record);
      tx.oncomplete = resolve;
      tx.onerror = () => reject(new Error("Firefox could not save chunk checkpoint metadata."));
    });
  }

  async put(track, index, blob) {
    return new Promise((resolve, reject) => {
      const tx = this.db.transaction("parts", "readwrite");
      tx.objectStore("parts").put({key: [this.id, track, index], blob, created: Date.now()});
      tx.oncomplete = resolve;
      tx.onerror = tx.onabort = () => reject(new Error("Firefox could not store a chunk. Check available disk space."));
    });
  }

  async assemble(track, expectedCount) {
    return new Promise((resolve, reject) => {
      const tx = this.db.transaction("parts", "readonly");
      const query = IDBKeyRange.bound([this.id, track, 0], [this.id, track, Number.MAX_SAFE_INTEGER]);
      const parts = [];
      let valid = true;
      tx.objectStore("parts").openCursor(query).onsuccess = event => {
        const cursor = event.target.result;
        if (!cursor) return;
        if (cursor.value.key[2] !== parts.length) valid = false;
        parts.push(cursor.value.blob);
        cursor.continue();
      };
      tx.oncomplete = () => {
        if (!valid || parts.length !== expectedCount) {
          reject(new Error("Stored chunks are missing. Start a new chunk download."));
        } else {
          resolve(new Blob(parts));
        }
      };
      tx.onerror = () => reject(new Error("Firefox could not assemble the stored chunks."));
    });
  }

  async clearPartsOnly() {
    if (!this.db) return;
    await new Promise((resolve, reject) => {
      const tx = this.db.transaction("parts", "readwrite");
      tx.objectStore("parts").delete(IDBKeyRange.bound([this.id], [this.id, "\uffff"]));
      tx.oncomplete = resolve;
      tx.onerror = reject;
    });
  }

  async clear() {
    if (!this.db) return;
    await new Promise((resolve, reject) => {
      const tx = this.db.transaction(["parts", "meta"], "readwrite");
      tx.objectStore("parts").delete(IDBKeyRange.bound([this.id], [this.id, "\uffff"]));
      tx.objectStore("meta").delete(this.id);
      tx.oncomplete = resolve;
      tx.onerror = reject;
    });
    this.db.close();
    this.db = null;
  }
};
