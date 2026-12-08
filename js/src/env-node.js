// Node: a folder of JSON files (default <os tmp>/kwayri-cache). Images are not downloaded; callers get URLs.
import { mkdir, readFile, rm, writeFile, rename } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

let seq = 0;

function folderStorage(dir) {
  const file = (key) => join(dir, encodeURIComponent(key) + '.json');
  const queue = new Map();
  let made;
  return {
    get: (key) => readFile(file(key), 'utf8').catch(() => null),
    set(key, value) {
      const run = async () => {
        await (made ||= mkdir(dir, { recursive: true }));
        const temp = `${file(key)}.${process.pid}.${Date.now()}.${++seq}.tmp`;
        try {
          await writeFile(temp, value);
          await rename(temp, file(key));
        } catch (error) {
          await rm(temp, { force: true }).catch(() => {});
          throw error;
        }
      };
      const next = (queue.get(key) || Promise.resolve()).then(run, run);
      queue.set(key, next);
      return next.finally(() => { if (queue.get(key) === next) queue.delete(key); });
    },
    delete: (key) => rm(file(key), { force: true }),
  };
}

export const nodeEnv = {
  isDev: () => process.env.NODE_ENV !== 'production',
  storage: (options) => (options.storage !== undefined ? options.storage : folderStorage(options.dir || join(tmpdir(), 'kwayri-cache'))),
  media: () => null,
  languages: () => [process.env.LC_ALL, process.env.LANG?.split('.')[0], Intl.DateTimeFormat().resolvedOptions().locale].filter(Boolean),
  onForeground: () => () => {},
};
