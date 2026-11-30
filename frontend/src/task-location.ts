import { computed } from 'vue'
import { useRoute, useRouter } from 'vue-router'

/** 仅保存记录编号及展示标签，不将对话正文、认证信息放入地址；刷新不触发业务写入。 */
export function useTaskLocation(key: string) {
  const route = useRoute()
  const router = useRouter()
  const selectedId = computed(() =>
    typeof route.query[key] === 'string' ? (route.query[key] as string) : '',
  )
  function remember(id: string | null) {
    if (selectedId.value === (id ?? '')) return
    void router.replace({ query: { ...route.query, [key]: id || undefined } })
  }
  return { selectedId, remember }
}
