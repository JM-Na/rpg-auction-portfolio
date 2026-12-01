-- 기존 아이템과 경매의 강화 값은 0으로 읽히며, 이전 앱의 INSERT에도 같은 기본값을 사용한다.
ALTER TABLE item_instances
    ADD COLUMN enhancement_level SMALLINT NOT NULL DEFAULT 0,
    ADD CONSTRAINT item_instances_enhancement_level_range CHECK (enhancement_level BETWEEN 0 AND 15);

ALTER TABLE auctions
    ADD COLUMN item_enhancement_level SMALLINT NOT NULL DEFAULT 0,
    ADD CONSTRAINT auctions_item_enhancement_level_range CHECK (item_enhancement_level BETWEEN 0 AND 15);

CREATE TABLE item_option_definitions (
    code TEXT PRIMARY KEY CHECK (code ~ '^[A-Z][A-Z0-9_]{0,31}$'),
    display_name TEXT NOT NULL CHECK (btrim(display_name) <> ''),
    unit TEXT NOT NULL CHECK (unit IN ('POINTS', 'BASIS_POINTS'))
);

-- 옵션 행이 없으면 옵션 없음이다. 한 아이템의 같은 코드에는 값 한 개만 저장한다.
CREATE TABLE item_instance_options (
    item_id BIGINT NOT NULL REFERENCES item_instances (id),
    option_code TEXT NOT NULL REFERENCES item_option_definitions (code),
    value INTEGER NOT NULL CHECK (value BETWEEN 1 AND 10000),
    PRIMARY KEY (item_id, option_code)
);

-- 이후 등록 단계에서 당시 옵션을 별도로 저장할 수 있도록 경매의 옵션 테이블을 마련한다.
CREATE TABLE auction_item_options (
    auction_id BIGINT NOT NULL REFERENCES auctions (id),
    option_code TEXT NOT NULL REFERENCES item_option_definitions (code),
    value INTEGER NOT NULL CHECK (value BETWEEN 1 AND 10000),
    PRIMARY KEY (auction_id, option_code)
);

INSERT INTO item_option_definitions (code, display_name, unit)
VALUES ('ATTACK_POWER', '공격력', 'POINTS'),
       ('CRITICAL_RATE', '치명타 확률', 'BASIS_POINTS');
