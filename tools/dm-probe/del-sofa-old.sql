DELETE FROM zing_ccr_db_prod.derived_sofa WHERE load_batch = 'e2e-sofa-20261101';
DELETE FROM zing_ccr_db_prod.fact_score WHERE load_batch = 'e2e-score-20261101';
SELECT COUNT(1) AS derived_rows FROM zing_ccr_db_prod.derived_sofa;
