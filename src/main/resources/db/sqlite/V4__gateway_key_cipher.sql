-- V4：网关 Key 存一份加密的明文（管理台「看一眼」用）。
-- 为什么改主意：原来只存哈希（丢了只能重建），但本机工具的管理台就在自己面前，
-- 「忘了 Key 还得重新生成一把」的痛苦比「本地 SQLite 里多一列密文」大得多。
-- 加密用主密钥（AES-GCM），和上游 Key 的存法一致。
ALTER TABLE gateway_key ADD COLUMN token_cipher BLOB;
