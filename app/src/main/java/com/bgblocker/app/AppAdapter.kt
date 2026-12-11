package com.bgblocker.app

import android.graphics.drawable.Drawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.materialswitch.MaterialSwitch

data class AppItem(
    val name: String,
    val packageName: String,
    val icon: Drawable,
    var allowedInBg: Boolean
)

class AppAdapter(
    private val onToggle: (AppItem, Boolean) -> Unit
) : RecyclerView.Adapter<AppAdapter.VH>() {

    private var allItems: List<AppItem> = emptyList()
    private var visibleItems: List<AppItem> = emptyList()
    private var currentQuery: String = ""

    fun submitList(items: List<AppItem>) {
        allItems = items
        applyFilter(currentQuery)
    }

    fun applyFilter(query: String) {
        currentQuery = query.trim().lowercase()
        visibleItems = if (currentQuery.isEmpty()) {
            allItems
        } else {
            allItems.filter {
                it.name.lowercase().contains(currentQuery) ||
                    it.packageName.lowercase().contains(currentQuery)
            }
        }
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_app, parent, false)
        return VH(v)
    }

    override fun getItemCount(): Int = visibleItems.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = visibleItems[position]
        holder.ivIcon.setImageDrawable(item.icon)
        holder.tvName.text = item.name
        holder.tvPkg.text = if (item.allowedInBg) {
            "Allowed in background • ${item.packageName}"
        } else {
            "Blocked in background • ${item.packageName}"
        }

        holder.switchAllow.setOnCheckedChangeListener(null)
        holder.switchAllow.isChecked = item.allowedInBg
        holder.switchAllow.setOnCheckedChangeListener { _, isChecked ->
            item.allowedInBg = isChecked
            holder.tvPkg.text = if (isChecked) {
                "Allowed in background • ${item.packageName}"
            } else {
                "Blocked in background • ${item.packageName}"
            }
            onToggle(item, isChecked)
        }
    }

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val ivIcon: ImageView = v.findViewById(R.id.ivIcon)
        val tvName: TextView = v.findViewById(R.id.tvAppName)
        val tvPkg: TextView = v.findViewById(R.id.tvPkgName)
        val switchAllow: MaterialSwitch = v.findViewById(R.id.switchAllowBg)
    }
}
