import { mkdirSync, writeFileSync } from 'node:fs';
import { DatabaseSync } from 'node:sqlite';

export function fixture(dir, count) {
  const base = dir + '/antigravity';
  mkdirSync(base, { recursive: true });
  mkdirSync(dir + '/config/projects', { recursive: true });
  for (let i = 0; i < 10; i++)
    writeFileSync(
      dir + '/config/projects/p' + i + '.json',
      JSON.stringify({
        id: 'p' + i,
        name: 'Project ' + i,
        projectResources: {
          resources: [{ folderUri: 'file:///tmp/fixture' + i }],
        },
      }),
    );
  const db = new DatabaseSync(base + '/conversation_summaries.db');
  db.exec(`CREATE TABLE conversation_summaries(conversation_id TEXT PRIMARY KEY,project_id,title,last_modified_time,not_fully_idle,status,step_count,source,app_data_dir,nesting_depth);
    CREATE TABLE conversations_fts(conversation_id,chunk_index,user_body,agent_body,user_step_byte_offsets,agent_step_byte_offsets,archived,chunk_first_step,chunk_last_step);
    CREATE INDEX lookup ON conversations_fts(conversation_id);
    BEGIN`);
  const summary = db.prepare(
    "INSERT INTO conversation_summaries VALUES(?,?,?,?,0,'CASCADE_RUN_STATUS_IDLE',?,'','antigravity',0)",
  );
  const text = db.prepare(
    'INSERT INTO conversations_fts VALUES(?,0,?,?,?,?,0,0,?)',
  );
  for (let i = 0; i < count; i++) {
    const n = i === 0 ? 1000 : 2;
    summary.run(
      't' + i,
      'p' + (i % 10),
      '测试 thread ' + i,
      new Date(1800000000000 - i * 1000).toISOString(),
      BigInt(n * 2),
    );
    const offsets = (bit, len) =>
      Buffer.from(
        JSON.stringify(
          Array.from({ length: n }, (_, j) => [j * 2 + bit, len * j]),
        ),
      );
    text.run(
      't' + i,
      'input\n'.repeat(n),
      ('needle ' + 'a'.repeat(120) + '\n').repeat(n),
      offsets(0, 6),
      offsets(1, 128),
      BigInt(n * 2 - 1),
    );
  }
  db.exec('COMMIT');
  db.close();
}
