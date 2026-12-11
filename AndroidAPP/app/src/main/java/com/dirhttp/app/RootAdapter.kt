package com.dirhttp.app

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.dirhttp.app.data.SharedRoot
import com.dirhttp.app.databinding.ItemRootBinding

class RootAdapter(
    private val onCopy: (SharedRoot) -> Unit,
    private val onRemove: (SharedRoot) -> Unit
) : RecyclerView.Adapter<RootAdapter.RootViewHolder>() {

    private data class CountLabel(val text: String, val isError: Boolean)

    private val roots = mutableListOf<SharedRoot>()
    private val countLabels = mutableMapOf<String, CountLabel>()
    private var apiBaseUrl: String = ""

    init {
        setHasStableIds(true)
    }

    fun setApiBaseUrl(baseUrl: String) {
        val normalized = baseUrl.trimEnd('/')
        if (normalized == apiBaseUrl) return
        apiBaseUrl = normalized
        if (itemCount > 0) notifyItemRangeChanged(0, itemCount)
    }

    fun submitRoots(newRoots: List<SharedRoot>) {
        roots.clear()
        roots.addAll(newRoots)
        val validIds = newRoots.mapTo(HashSet()) { it.id }
        countLabels.keys.retainAll(validIds)
        notifyDataSetChanged()
    }

    fun setCount(rootId: String, text: String, isError: Boolean) {
        countLabels[rootId] = CountLabel(text, isError)
        val index = roots.indexOfFirst { it.id == rootId }
        if (index >= 0) notifyItemChanged(index)
    }

    override fun getItemId(position: Int): Long = roots[position].id.hashCode().toLong()

    override fun getItemCount(): Int = roots.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RootViewHolder {
        val binding = ItemRootBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return RootViewHolder(binding)
    }

    override fun onBindViewHolder(holder: RootViewHolder, position: Int) {
        holder.bind(roots[position])
    }

    inner class RootViewHolder(
        private val binding: ItemRootBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(root: SharedRoot) {
            val context = binding.root.context
            binding.rootName.text = root.displayName
            binding.rootApiPath.text = context.getString(
                R.string.root_url_format,
                apiBaseUrl,
                root.id
            )

            val count = countLabels[root.id]
            binding.rootCount.text = count?.text ?: context.getString(R.string.counting_files)
            binding.rootCount.setTextColor(
                ContextCompat.getColor(
                    context,
                    if (count?.isError == true) R.color.md_error else R.color.md_on_surface_variant
                )
            )
            binding.rootCount.setCompoundDrawablesWithIntrinsicBounds(
                if (count?.isError == true) R.drawable.ic_warning else 0,
                0,
                0,
                0
            )
            binding.rootCount.compoundDrawablePadding =
                (4 * context.resources.displayMetrics.density).toInt()

            binding.copyButton.contentDescription = context.getString(
                R.string.copy_root_api_description,
                root.displayName
            )
            binding.removeButton.contentDescription = context.getString(
                R.string.remove_directory_description,
                root.displayName
            )
            binding.copyButton.setOnClickListener { onCopy(root) }
            binding.removeButton.setOnClickListener { onRemove(root) }
            binding.rootApiPath.setOnClickListener { onCopy(root) }
            binding.rootApiPath.alpha = if (binding.rootApiPath.isClickable) 1f else 0.7f
        }
    }
}
