-- T4.115/C4：分段转写进度。RUNNING 期间由 worker 在每片完成时更新（slice_done/slice_total），
-- 置 DONE / DEAD（markFailure 收口）时清成 NULL——进度是「过程态」数据，终态不留残值。
-- 详情接口仅 status = 'RUNNING' 且 slice_total >= 2 时对外输出两键（T4.115/C5），其余状态恒 null。
ALTER TABLE task ADD COLUMN slice_done INTEGER;
ALTER TABLE task ADD COLUMN slice_total INTEGER;
