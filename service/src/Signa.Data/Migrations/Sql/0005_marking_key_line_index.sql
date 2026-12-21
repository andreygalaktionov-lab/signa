-- Этап 3, дополнение (ADR-0007 §3): ключ пачки маркировки и индексы пересчёта факта.

-- 1. «Код маркировки один раз в задании» — по ключу GTIN-14 + GS + серийный номер (AI 01 + AI 21), а не по строке кода:
-- одна пачка, прочитанная с разделителями GS и без, с ведущим GS (ML Kit), — один ключ. Так же считает ТСД
-- (uz.signa.tsd.domain.CodeInput.markKey). raw хранится как пришёл, marking_code — нормализованный фильтром код.
alter table scan_event add column marking_key text;

-- Заполнение для уже сохранённых сканов: серийный номер — после «21», идущего сразу за GTIN, до GS или конца строки.
-- Код другого вида оставляет ключом саму строку (как было).
update scan_event set marking_key = case
        when marking_code ~ '^01[0-9]{14}21' then substr(marking_code, 3, 14) || chr(29) || substring(marking_code from '^01[0-9]{14}21([^\x1d]*)')
        else marking_code end
    where marking_code is not null;

-- Если по новому ключу в задании уже есть повторы среди действующих сканов, первый (по id) остаётся ключом пачки,
-- у остальных ключ снимается — иначе уникальный индекс не построится. Скан и его количество не меняются.
update scan_event e set marking_key = null
    where e.marking_key is not null and e.kind = 'scan' and not e.undone and e.reject is null
      and exists (select 1 from scan_event f
                  where f.task_id = e.task_id and f.marking_key = e.marking_key and f.kind = 'scan' and not f.undone
                    and f.reject is null and f.id < e.id);

drop index scan_event_marking_uq;
create unique index scan_event_marking_uq on scan_event (task_id, marking_key)
    where marking_key is not null and kind = 'scan' and not undone and reject is null;

-- 2. Пересчёт факта строки: последняя действующая правка (маленький частичный индекс) и сканы после неё (диапазон по id
-- внутри строки). Индекс 0004 был частичным («where line_id is not null») — для коррелированного условия планировщик
-- выбирал первичный ключ и перебирал всю таблицу на каждую строку (замер этапа 3: 13 с на 300 строк при 100 000 сканов).
drop index scan_event_line_ix;
create index scan_event_line_ix on scan_event (line_id, id);
create index scan_event_line_base_ix on scan_event (line_id, id)
    where kind in ('set_qty', 'reset_line') and not undone and reject is null;

-- Подсказка планировщику: различных строк не меньше 1 % от числа сканов. Без неё статистика, собранная, пока почти все
-- сканы относятся к одной строке (свежая база, пересчёт одного товара), даёт оценку «line_id = x подходит почти ко всем
-- строкам», и тот же перебор возвращается. Применяется при каждом ANALYZE.
alter table scan_event alter column line_id set (n_distinct = -0.01);
