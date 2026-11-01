SELECT 'stg_observe_module_item_record' AS t, COUNT(1) AS n FROM zing_ccr_db_prod.stg_observe_module_item_record
UNION ALL SELECT 'stg_io_module_item_record', COUNT(1) FROM zing_ccr_db_prod.stg_io_module_item_record
UNION ALL SELECT 'stg_measure_module_item_record', COUNT(1) FROM zing_ccr_db_prod.stg_measure_module_item_record
UNION ALL SELECT 'stg_patient_info_lis_item', COUNT(1) FROM zing_ccr_db_prod.stg_patient_info_lis_item
UNION ALL SELECT 'stg_advice_execute', COUNT(1) FROM zing_ccr_db_prod.stg_advice_execute
UNION ALL SELECT 'stg_tube_record', COUNT(1) FROM zing_ccr_db_prod.stg_tube_record
UNION ALL SELECT 'stg_patient_info', COUNT(1) FROM zing_ccr_db_prod.stg_patient_info
UNION ALL SELECT 'stg_crrt_module_item_record', COUNT(1) FROM zing_ccr_db_prod.stg_crrt_module_item_record
UNION ALL SELECT 'stg_ecmo_module_item_record', COUNT(1) FROM zing_ccr_db_prod.stg_ecmo_module_item_record
