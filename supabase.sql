create table profiles(id uuid primary key references auth.users on delete cascade,
  email text, salt text, chk text, paid_until timestamptz, is_admin boolean not null default false);
create table photos(user_id uuid references auth.users on delete cascade, uid text,
  deleted boolean not null default false, primary key(user_id, uid));
create function new_user() returns trigger language plpgsql security definer set search_path = public as
$$ begin insert into profiles(id, email) values (new.id, new.email); return new; end $$;
create trigger on_signup after insert on auth.users for each row execute function new_user();
create function is_admin() returns boolean language sql security definer set search_path = public as
$$ select coalesce((select is_admin from profiles where id = auth.uid()), false) $$;
create function active() returns boolean language sql security definer set search_path = public as
$$ select coalesce((select paid_until > now() from profiles where id = auth.uid()), false) $$;
create function extend(target uuid, days int) returns void language plpgsql security definer set search_path = public as
$$ begin
  if not is_admin() then raise exception 'forbidden'; end if;
  update profiles set paid_until = case when days = 0 then null
    else greatest(coalesce(paid_until, now()), now()) + make_interval(days => days) end where id = target;
end $$;

alter table profiles enable row level security;
alter table photos enable row level security;
create policy p_read on profiles for select using (id = auth.uid() or is_admin());
create policy p_upd on profiles for update using (id = auth.uid());
revoke insert, update, delete on profiles from anon, authenticated;
grant update(salt, chk) on profiles to authenticated;
create policy ph_read on photos for select using (user_id = auth.uid());
create policy ph_add on photos for insert with check (user_id = auth.uid() and active());
create policy ph_upd on photos for update using (user_id = auth.uid() and active());

insert into storage.buckets(id, name, public) values ('vault', 'vault', false);
create policy f_read on storage.objects for select using (bucket_id = 'vault' and (storage.foldername(name))[1] = auth.uid()::text);
create policy f_add on storage.objects for insert with check (bucket_id = 'vault' and (storage.foldername(name))[1] = auth.uid()::text and active());
create policy f_upd on storage.objects for update using (bucket_id = 'vault' and (storage.foldername(name))[1] = auth.uid()::text and active());
create policy f_del on storage.objects for delete using (bucket_id = 'vault' and (storage.foldername(name))[1] = auth.uid()::text and active());
-- بعد إنشاء حسابك من التطبيق، اجعل نفسك أدمن:
-- update profiles set is_admin = true where email = 'you@example.com';
