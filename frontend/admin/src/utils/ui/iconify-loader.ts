/**
 * 离线图标加载器
 *
 * 用于在内网或无法访问 Iconify CDN 的环境下加载图标：预注册本地图标集数据，
 * 避免运行时请求 https://api.iconify.design 导致图标缺失。
 *
 * @module utils/ui/iconify-loader
 */
import { addCollection } from '@iconify/vue'
import riIcons from '@iconify-json/ri/icons.json'
import iconamoonIcons from '@iconify-json/iconamoon/icons.json'

addCollection(riIcons as any)
addCollection(iconamoonIcons as any)
