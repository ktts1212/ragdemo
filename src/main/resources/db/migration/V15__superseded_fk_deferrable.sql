-- P2-D2b-A: deferred self-FK so supersede happens before new row insert.
ALTER TABLE long_term_memories DROP CONSTRAINT IF EXISTS long_term_memories_superseded_by_fkey;
ALTER TABLE long_term_memories ADD CONSTRAINT long_term_memories_superseded_by_fkey
    FOREIGN KEY (superseded_by) REFERENCES long_term_memories (memory_id)
    DEFERRABLE INITIALLY DEFERRED;
