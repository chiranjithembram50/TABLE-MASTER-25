-- TABLE MASTER 25: Seed Catalogs (Achievements, Rewards, Initial Tournaments)

INSERT INTO public.achievements (id, title, description, icon_name, reward_xp, reward_coins, reward_diamonds) VALUES
('first_correct', 'First Spark', 'Answer your first multiplication question correctly', 'star', 25, 20, 0),
('questions_100', 'Century Solver', 'Complete 100 total multiplication questions', 'bolt', 100, 75, 1),
('questions_500', 'Calculation Engine', 'Complete 500 total multiplication questions', 'rocket', 300, 200, 3),
('streak_7', '7-Day Streak', 'Learn 7 days in a row', 'flame', 200, 150, 2),
('explorer_25', '25 Tables Explorer', 'Practice all 25 multiplication tables', 'explore', 250, 180, 3),
('master_5', 'Starter Legend', 'Master Tables 1–5 at 90%+', 'medal', 150, 100, 2),
('master_15', 'Teen Conqueror', 'Master 15 multiplication tables', 'trophy', 400, 300, 5),
('math_master', 'Table Master 25', 'Master all 25 multiplication tables!', 'crown', 1000, 800, 15),
('speed_champ', 'Speed Champion', 'Score 150+ in Speed Challenge', 'timer', 150, 100, 2),
('perfect_accuracy', 'Perfect Accuracy', 'Finish a 10+ question exam with 100% accuracy', 'check', 180, 120, 2),
('boss_slayer', 'Boss Slayer', 'Defeat a Monster Boss in battle', 'sword', 180, 140, 2),
('multiplayer_champ', 'Arena Victor', 'Win an online multiplayer battle', 'people', 220, 150, 3),
('unlock_guardian', 'Focus Guardian', 'Complete a Math To Unlock challenge', 'lock', 120, 80, 1)
ON CONFLICT (id) DO NOTHING;

INSERT INTO public.rewards (id, category, name, description, price_coins, price_diamonds) VALUES
('avatar_astronaut', 'AVATAR', 'Star Explorer', 'Cosmic helmet badge', 0, 0),
('avatar_ninja', 'AVATAR', 'Number Ninja', 'Stealth math master', 150, 0),
('avatar_wizard', 'AVATAR', 'Arcane Wizard', 'Spellbook of 25 tables', 300, 2),
('avatar_crown', 'AVATAR', 'Golden Monarch', 'Royal Grandmaster crest', 0, 15),
('robot_classic', 'ROBOT', 'Classic MATHY', 'Friendly cyan-blue bot', 0, 0),
('robot_gold', 'ROBOT', 'Cyber Gold MATHY', 'Championship chassis', 250, 0),
('robot_emerald', 'ROBOT', 'Bio-Bot MATHY', 'Emerald glow circuits', 200, 1),
('robot_cosmic', 'ROBOT', 'Nebula MATHY', 'Starlight visor', 0, 10),
('car_bolt', 'CAR', 'Cyan Bolt', 'Starter turbo racer', 0, 0),
('car_flame', 'CAR', 'Blaze GT', 'Fiery orange nitro machine', 180, 0),
('car_phantom', 'CAR', 'Phantom X', 'Violet hypercar', 350, 3),
('car_nova', 'CAR', 'Hyper Nova', 'Diamond-tier apex car', 0, 12),
('theme_arcade', 'THEME', 'Neon Arcade', 'Deep space indigo & cyan', 0, 0),
('theme_emerald', 'THEME', 'Emerald Forest', 'Fresh teal & mint energy', 200, 0),
('theme_sunset', 'THEME', 'Solar Sunset', 'Warm amber & crimson glow', 250, 2),
('theme_royal', 'THEME', 'Royal Obsidian', 'Luxury gold & obsidian', 0, 8)
ON CONFLICT (id) DO NOTHING;

INSERT INTO public.tournament (title, cadence, status, starts_at, ends_at, reward_coins, reward_diamonds) VALUES
('Daily Sprint Cup', 'DAILY', 'ACTIVE', NOW(), NOW() + INTERVAL '1 day', 300, 5),
('Weekly Champions Bracket', 'WEEKLY', 'ACTIVE', NOW(), NOW() + INTERVAL '7 days', 800, 15),
('Monthly Grandmaster Open', 'MONTHLY', 'UPCOMING', NOW() + INTERVAL '1 day', NOW() + INTERVAL '30 days', 2000, 40)
ON CONFLICT DO NOTHING;
