-- ============================================================
-- 统一评论模型：店铺评价和笔记评论都存 tb_blog_comments
--
--   tb_blog_comments.shop_id  评价所属店铺
--   tb_blog_comments.blog_id  关联笔记；0 表示只针对店铺的评价
--   tb_blog_comment_likes     评论点赞（一个用户一条评论一次）
--
-- 同时把旧的 tb_shop_comments 数据迁入 tb_blog_comments，然后删除旧表。
-- ============================================================

ALTER TABLE tb_blog_comments
    ADD COLUMN shop_id bigint unsigned DEFAULT NULL COMMENT '所属店铺id' AFTER blog_id,
    ADD KEY idx_comment_shop_time (shop_id, create_time),
    ADD KEY idx_comment_user_time (user_id, create_time);

-- 已有笔记评论：从笔记反填店铺
UPDATE tb_blog_comments c
JOIN tb_blog b ON b.id = c.blog_id
SET c.shop_id = b.shop_id
WHERE c.shop_id IS NULL;

-- 迁移旧的店铺评价
INSERT INTO tb_blog_comments
    (user_id, blog_id, shop_id, parent_id, answer_id, content, liked, status, create_time, update_time)
SELECT user_id,
       IFNULL(blog_id, 0),
       shop_id,
       0,
       0,
       content,
       IFNULL(liked, 0),
       IFNULL(status, 0),
       create_time,
       update_time
FROM tb_shop_comments;

CREATE TABLE IF NOT EXISTS tb_blog_comment_likes (
    id bigint unsigned NOT NULL AUTO_INCREMENT,
    comment_id bigint unsigned NOT NULL,
    user_id bigint unsigned NOT NULL,
    create_time timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (id) USING BTREE,
    UNIQUE KEY uk_comment_user (comment_id, user_id),
    KEY idx_user (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci COMMENT='评论点赞';

DROP TABLE IF EXISTS tb_shop_comment_likes;
DROP TABLE IF EXISTS tb_shop_comments;
