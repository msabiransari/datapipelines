-- DP Pages first use (#1431): the durable intent of a workspace's first Pages write.
-- A row whose pair is set is a RECORD: the first use began under this witness fence with this operation and has not
-- committed. The commit or cancellation of sequence 1 clears the pair; a row without it is a confirmed marker.
ALTER TABLE public.site_continuity
    ADD COLUMN first_use_fence BIGINT,
    ADD COLUMN first_use_operation_id UUID,
    ADD CONSTRAINT chk_site_continuity_first_use CHECK (
        (first_use_fence IS NULL) = (first_use_operation_id IS NULL)
        AND (first_use_fence IS NULL OR (first_use_fence >= 0 AND committed_sequence = 0 AND metadata_epoch = 0 AND binding_id IS NULL))
    );
