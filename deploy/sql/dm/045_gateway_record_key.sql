-- Preserve the vendor identifier when the standard observation key is shortened.
ALTER TABLE zing_ccr_db_prod.stg_observe_module_item_record ADD COLUMN gateway_record_key VARCHAR(96);
COMMENT ON COLUMN zing_ccr_db_prod.stg_observe_module_item_record.gateway_record_key IS '网关来源记录原始键';
