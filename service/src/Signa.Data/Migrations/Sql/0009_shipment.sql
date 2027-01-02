-- ADR-0013: комментарий кладовщика при завершении задания (настройка операции comment).
alter table task add column finish_comment text;
