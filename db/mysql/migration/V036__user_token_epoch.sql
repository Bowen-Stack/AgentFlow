-- AF4-03：账号注销/封禁即时生效。
-- token_epoch 写进 JWT 的 epoch claim；注销、封禁时自增，服务端校验 epoch 不一致或账号非
-- ACTIVE 即 401。此前注销只吊销当前 access token（+ 刷新令牌），其他终端已签发的 access
-- token 在 TTL（默认 900s）内仍然可用。
ALTER TABLE app_user ADD COLUMN token_epoch INT NOT NULL DEFAULT 0 AFTER status;
