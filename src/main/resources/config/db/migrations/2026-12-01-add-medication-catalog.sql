BEGIN;

CREATE TABLE medication_catalog (
    id BIGSERIAL PRIMARY KEY,
    code VARCHAR(255) NOT NULL,
    name VARCHAR(255) NOT NULL,
    spec VARCHAR(255) NOT NULL,
    dose DOUBLE PRECISION NOT NULL,
    dose_unit VARCHAR(255) NOT NULL,
    package_count INTEGER NOT NULL,
    package_unit VARCHAR(255) NOT NULL,
    should_calculate_rate BOOLEAN NOT NULL,
    type INTEGER NOT NULL REFERENCES medication_types (id),
    company VARCHAR(255),
    price DOUBLE PRECISION NOT NULL,
    created_at TIMESTAMP NOT NULL,
    created_by VARCHAR(255),
    confirmed BOOLEAN NOT NULL DEFAULT false,
    confirmed_by VARCHAR(255),
    is_deleted BOOLEAN NOT NULL DEFAULT false,
    deleted_by VARCHAR(255),
    deleted_at TIMESTAMP
);
CREATE UNIQUE INDEX uq_medication_catalog_active_identity
    ON medication_catalog (code, name, spec, company)
    WHERE is_deleted = false AND company IS NOT NULL;
CREATE UNIQUE INDEX uq_medication_catalog_active_identity_no_company
    ON medication_catalog (code, name, spec)
    WHERE is_deleted = false AND company IS NULL;
CREATE INDEX idx_medication_catalog_type ON medication_catalog (type);
COMMENT ON TABLE medication_catalog IS '药品目录';
COMMENT ON COLUMN medication_catalog.company IS '生产厂家，NULL 表示未知';

-- 沿用旧字典的空值默认值；空类型和找不到的类型统一使用内置类型 0（其他）。
INSERT INTO medication_catalog (
    code, name, spec, dose, dose_unit, package_count, package_unit,
    should_calculate_rate, type, company, price, created_at, created_by, confirmed, confirmed_by
)
SELECT
    m.code, m.name, m.spec, m.dose, m.dose_unit,
    COALESCE(m.package_count, 0),
    COALESCE(m.package_unit, ''),
    COALESCE(m.should_calculate_rate, false),
    COALESCE(t.id, 0),
    -- 按目录接口的 Java String.strip() 规则去除首尾空白，空厂家统一为 NULL。
    NULLIF(btrim(m.company,
        U&'\0009\000A\000B\000C\000D\001C\001D\001E\001F\0020\1680'
        || U&'\2000\2001\2002\2003\2004\2005\2006\2008\2009\200A\2028\2029\205F\3000'
    ), ''),
    COALESCE(m.price, 0.0),
    m.created_at, m.created_by, m.confirmed, m.confirmed_by
FROM medications m
LEFT JOIN medication_types t ON t.id = m.type;

GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE medication_catalog TO jingyi_icis_engine;
GRANT USAGE, SELECT ON SEQUENCE medication_catalog_id_seq TO jingyi_icis_engine;

COMMIT;
