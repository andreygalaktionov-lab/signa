-- ADR-0012, уточнение: один штрихкод у нескольких товаров 1С (товар выбирает кладовщик на ТСД).
-- Пара «код — товар» одна; у Excel и привязки на ТСД, как прежде, у кода один владелец.
drop index barcode_value_uq;
create unique index barcode_value_item_uq on barcode (value, item_id);
create unique index barcode_value_own_uq on barcode (value) where source <> '1c' and not deleted;
