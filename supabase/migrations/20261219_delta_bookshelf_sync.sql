-- ======================================================================================
-- Graphite Supabase Migration: Delta Sync Watermark Indexes & Bookshelf Sync Support
-- Project: Graphite Android Client
-- ======================================================================================

-- Ensure composite index supports fast incremental watermark queries (updated_at_millis > ?)
CREATE INDEX IF NOT EXISTS notebooks_user_id_updated_idx
    ON public.notebooks(user_id, updated_at_millis);

-- Optional native public.books table (Bookshelf sync already operates seamlessly via
-- public.notebooks rows tagged with folder_id = '__GRAPHITE_BOOK__' under existing RLS).
CREATE TABLE IF NOT EXISTS public.books (
    id TEXT PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES auth.users(id) ON DELETE CASCADE DEFAULT auth.uid(),
    title TEXT NOT NULL,
    author TEXT NOT NULL DEFAULT 'Unknown Author',
    progress_percent INT NOT NULL DEFAULT 0,
    total_chapters INT NOT NULL DEFAULT 1,
    current_chapter INT NOT NULL DEFAULT 1,
    last_read_time_millis BIGINT NOT NULL DEFAULT 0,
    has_been_read BOOLEAN NOT NULL DEFAULT false,
    is_bookmarked BOOLEAN NOT NULL DEFAULT false,
    is_favorite BOOLEAN NOT NULL DEFAULT false,
    drive_file_id TEXT,
    drive_folder_id TEXT,
    drive_folder_name TEXT,
    root_drive_folder_id TEXT,
    updated_at_millis BIGINT NOT NULL DEFAULT (EXTRACT(EPOCH FROM now()) * 1000)::bigint,
    is_deleted BOOLEAN NOT NULL DEFAULT false
);

CREATE INDEX IF NOT EXISTS books_user_id_updated_idx
    ON public.books(user_id, updated_at_millis);

ALTER TABLE public.books ENABLE ROW LEVEL SECURITY;

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_policies WHERE tablename = 'books' AND policyname = 'Users can manage their own books') THEN
        CREATE POLICY "Users can manage their own books"
            ON public.books
            FOR ALL
            TO authenticated
            USING (auth.uid() = user_id)
            WITH CHECK (auth.uid() = user_id);
    END IF;
END $$;
