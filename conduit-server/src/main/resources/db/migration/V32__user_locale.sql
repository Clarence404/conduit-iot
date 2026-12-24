-- 国际化 A：账号保存的界面语言（可空 = 沿用浏览器本地偏好）。
alter table app_user add column locale varchar(8);
alter table app_user add constraint ck_app_user_locale check (locale in ('zh-CN', 'en'));
