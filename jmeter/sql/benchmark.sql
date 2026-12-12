-- 压测结果存档表（企业里对应 benchmark_run / benchmark_sql 的「降级模拟」）
-- 用法：run-benchmark.ps1 启动时自动执行本文件（CREATE TABLE IF NOT EXISTS，幂等）

CREATE TABLE IF NOT EXISTS benchmark_run (
  id          BIGINT AUTO_INCREMENT PRIMARY KEY,
  run_id      VARCHAR(32)  NOT NULL UNIQUE COMMENT '轮次 id，如 20261118-204840',
  git_branch  VARCHAR(96)           COMMENT '分支',
  git_commit  VARCHAR(40)           COMMENT '提交号，用来回答「这个版本比上个版本慢多少」',
  scenario    VARCHAR(64)           COMMENT '场景描述',
  threads     INT          NOT NULL COMMENT '并发线程数',
  stock       INT          NOT NULL COMMENT '初始库存',
  samples     INT                   COMMENT '请求数',
  errors      INT                   COMMENT '失败数（连接层）',
  error_rate  DECIMAL(6,2)          COMMENT '错误率 %',
  avg_ms      DECIMAL(10,2)         COMMENT '平均 RT',
  p99_ms      DECIMAL(10,2)         COMMENT 'P99',
  qps         DECIMAL(10,2)         COMMENT '吞吐',
  db_stock    INT                   COMMENT '压测后 DB 库存',
  db_orders   INT                   COMMENT '压测后订单数',
  duplicates  INT                   COMMENT '重复下单用户数',
  pending     INT                   COMMENT 'PEL 滞留消息数',
  jtl_path    VARCHAR(255)          COMMENT '原始结果文件路径',
  created_at  DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  KEY idx_created (created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='每跑一轮压测插一条';

CREATE TABLE IF NOT EXISTS benchmark_sql (
  id          BIGINT AUTO_INCREMENT PRIMARY KEY,
  run_id      VARCHAR(32) NOT NULL,
  digest_text VARCHAR(512)         COMMENT '归一化后的 SQL 模板',
  exec_count  BIGINT               COMMENT '执行次数',
  avg_ms      DECIMAL(12,3)        COMMENT '平均耗时',
  total_ms    DECIMAL(14,3)        COMMENT '累计耗时',
  created_at  DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  KEY idx_run (run_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='本轮压测的 SQL 画像（来自 performance_schema digest）';
